@file:OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy

package dev.phoneagent.app.adapters.surface

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** An app muted for the agent has its sound back once the user opens it on the main display. */
@RunWith(AndroidJUnit4::class)
class MainDisplaySoundsTest {
    private val host = FakeHost()
    private val device = FakeDevice().also { it.host = host }
    private val helper = FakeHelperCore()
    private val task = TaskId("t1")

    /** Agent displays with one of [task], on which [MAIL] was started and muted at [MUTED_AT]. */
    private suspend fun TestScope.muted(): HelperSurfaces {
        val source = FakeSource()
        val surfaces = helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(helper)
        runCurrent()
        surfaces.ready(task)
        advanceTimeBy(MUTED_AT - currentTime)
        surfaces.started(task, MAIL)
        advanceTimeBy(100)
        return surfaces
    }

    private fun HelperSurfaces.held(): HeldDisplay = checkNotNull(displayOf(task))

    /** An action started [ago] ms ago; its window lasts [WINDOW]. */
    private fun TestScope.action(
        surfaces: HelperSurfaces,
        ago: Long = 0,
    ) {
        surfaces.held().spills.watching(SpillJudge.Watch(currentTime - ago, WINDOW, topBefore = 1))
    }

    /** A window change of [packageName] at [at], reported now. */
    private fun TestScope.shows(
        at: Long = currentTime,
        packageName: String? = MAIL,
        displayId: Int = 0,
        type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        on: FakeHost = host,
    ) {
        check(on.flow.tryEmit(A11yEvent(displayId, type, packageName, "Main", at = at)))
        runCurrent()
    }

    @Test
    fun anAppShownOnTheMainDisplayHasItsSoundBackAtOnceWhenNoActionIsWatched() =
        runTest {
            val surfaces = muted()

            shows()

            assertEquals(mapOf(MAIL to false), helper.muted)
            assertEquals(emptyList<String>(), surfaces.held().mutes())
        }

    @Test
    fun anotherEventLeavesItMuted() =
        runTest {
            muted()

            shows(displayId = 12)
            val onTheAgentDisplay = helper.muted.toMap()
            shows(type = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            val content = helper.muted.toMap()
            shows(packageName = "com.other")
            shows(packageName = null)

            val stillMuted = mapOf(MAIL to true)
            assertEquals(listOf(stillMuted, stillMuted, stillMuted), listOf(onTheAgentDisplay, content, helper.muted))
        }

    @Test
    fun aWindowShownBeforeTheAppWasMutedOrJustThenIsNotTheUserOpeningItSince() =
        runTest {
            muted()

            shows(at = MUTED_AT - 1)
            shows(at = MUTED_AT)
            val before = helper.muted.toMap()
            shows(at = MUTED_AT + 1)

            assertEquals(mapOf(MAIL to true), before)
            assertEquals(mapOf(MAIL to false), helper.muted)
        }

    @Test
    fun anAppMutedAgainAfterItsHandoffIsNotUnmutedByAWindowOfTheHandoff() =
        runTest {
            val surfaces = muted()
            helper.top[surfaces.held().displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            advanceTimeBy(100)
            val during = currentTime
            shows()
            val rememberedDuring = surfaces.held().mutes()
            advanceTimeBy(100)

            surfaces.takeBack(ticket)
            shows(at = during)

            assertEquals("remembered for the take-back", listOf(MAIL), rememberedDuring)
            assertEquals(mapOf(MAIL to true), helper.muted)
        }

    @Test
    fun anAppShownWhileAnActionIsWatchedHasItsSoundBackOnceTheWindowEnds() =
        runTest {
            val surfaces = muted()
            action(surfaces, ago = 1_000)

            shows()
            advanceTimeBy(WINDOW - 1_000)
            runCurrent()
            val asTheWindowEnds = helper.muted.toMap()
            advanceTimeBy(1)
            runCurrent()

            assertEquals(mapOf(MAIL to true), asTheWindowEnds)
            assertEquals(mapOf(MAIL to false), helper.muted)
        }

    @Test
    fun theNextActionDoesNotPutItOffAgain() =
        runTest {
            val surfaces = muted()
            action(surfaces)
            shows()
            advanceTimeBy(WINDOW - 1_000)
            action(surfaces)
            advanceTimeBy(1_001)
            runCurrent()
            val afterItsWindow = helper.muted.toMap()

            surfaces.started(task, MAIL)
            val shown = currentTime + 1
            advanceTimeBy(2)
            action(surfaces)
            shows(at = shown)

            assertEquals(mapOf(MAIL to false), afterItsWindow)
            assertEquals("shown before the action watched now", mapOf(MAIL to false), helper.muted)
        }

    @Test
    fun anAppMovedBackMeanwhileStaysMuted() =
        runTest {
            val surfaces = muted()
            action(surfaces)
            advanceTimeBy(100)
            shows()
            val beforeTheMove = helper.calls.count { it == "setAudioMuted $MAIL false" }
            advanceTimeBy(100)
            surfaces.held().muteMoved(7, listOf(MAIL))

            advanceTimeBy(2 * WINDOW)
            runCurrent()

            assertEquals("not heard before it is moved back", 0, beforeTheMove)
            assertEquals(mapOf(MAIL to true), helper.muted)
            assertEquals(listOf(MAIL), surfaces.held().mutes())
        }

    @Test
    fun anUnmuteTheHelperDidNotConfirmIsAskedAgainAtTheNextWindowUntilItIs() =
        runTest {
            muted()
            val unmute = "setAudioMuted $MAIL false"
            helper.muteAnswer = { _, _ -> MuteAnswer.UNCERTAIN }
            shows()
            helper.muteAnswer = { _, _ -> MuteAnswer.DONE }
            shows(at = MUTED_AT)
            val byAnEarlierWindow = helper.calls.count { it == unmute }

            repeat(3) { shows() }

            assertEquals("not for a window before it was muted", 1, byAnEarlierWindow)
            assertEquals(mapOf(MAIL to false), helper.muted)
            assertEquals("once more, then it is confirmed", 2, helper.calls.count { it == unmute })
        }

    @Test
    fun theServiceConnectedNowIsFollowedAndAWaitOutlivesTheOneBefore() =
        runTest {
            val surfaces = muted()
            surfaces.started(task, CHAT)
            action(surfaces)
            advanceTimeBy(100)
            shows()
            device.host = null
            runCurrent()
            val next = FakeHost()
            device.host = next
            runCurrent()
            advanceTimeBy(2 * WINDOW)
            runCurrent()
            val afterTheWait = helper.muted.toMap()

            shows(packageName = CHAT, on = next)

            assertEquals(mapOf(MAIL to false, CHAT to true), afterTheWait)
            assertEquals(mapOf(MAIL to false, CHAT to false), helper.muted)
        }

    private companion object {
        const val MAIL = "com.mail"
        const val CHAT = "com.chat"
        const val MUTED_AT = 5_000L
        const val WINDOW = 6_000L
    }
}
