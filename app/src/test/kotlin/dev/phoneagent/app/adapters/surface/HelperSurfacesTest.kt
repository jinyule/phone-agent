@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.HelperSource
import dev.phoneagent.app.helper.ProbeReport
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.privileged.DisplayResult
import dev.phoneagent.privileged.ProbeKeys
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeSource

/** The app's SurfaceManager over the helper (WP14 design §1, C1–C16; D11–D13). */
@RunWith(AndroidJUnit4::class)
class HelperSurfacesTest {
    private class FakeSource : HelperSource {
        private val listeners = CopyOnWriteArrayList<() -> Unit>()
        var helper: HelperCore? = null

        override fun current(): HelperCore? = helper

        override fun onChange(listener: () -> Unit): AutoCloseable {
            listeners += listener
            return AutoCloseable { listeners -= listener }
        }

        fun connect(next: HelperCore?) {
            helper = next
            listeners.forEach { it() }
        }
    }

    private class FakeDevice : SurfaceDevice {
        override var sdk: Int = 36
        var main = DisplayShape(1440, 3120, 560)
        var exists: (Int) -> Boolean = { true }
        var host: ScreenHost? = FakeHost()
        val queues = ArrayList<FakeFrameQueue>()
        override var time: TimeSource = TimeSource.Monotonic

        override fun mainDisplay(): DisplayShape = main

        override fun displayExists(displayId: Int): Boolean = exists(displayId)

        override fun frames(
            width: Int,
            height: Int,
        ): FrameSource = FrameSource(FakeFrameQueue().also { queues += it })

        override fun accessibility(): ScreenHost? = host
    }

    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val other = TaskId("t2")

    private fun TestScope.surfaces(
        config: SurfaceConfig = SurfaceConfig(),
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): HelperSurfaces {
        device.time = testScheduler.timeSource
        return HelperSurfaces(source, device, backgroundScope, config, io).also { runCurrent() }
    }

    /** Connects [helper] and runs its probe. */
    private fun TestScope.connected(next: HelperCore = helper) {
        source.connect(next)
        runCurrent()
    }

    private fun probeFailed(detail: String) = unavailable(SurfaceUnavailableReason.PROBE_FAILED, detail)

    private fun unavailable(
        reason: SurfaceUnavailableReason,
        detail: String,
    ) = SurfaceCapability.Unavailable(reason, detail)

    private suspend fun HelperSurfaces.ready(task: TaskId): SurfaceRef =
        (agentDisplay(task) as SurfaceAllocation.Ready).surface

    /** The [IOException] [block] ends with; it must end with one. */
    private suspend fun failure(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (expected: IOException) {
            return expected
        }
        throw AssertionError("expected an IOException")
    }

    /** The message of the [ScreenUnavailableException] [block] ends with, or `null` when it returns. */
    private suspend fun unavailableBy(block: suspend () -> Unit): String? =
        try {
            block()
            null
        } catch (unavailable: ScreenUnavailableException) {
            unavailable.message
        }

    // Capability (C1)

    @Test
    fun beforeAndroid14ItIsTooOldAndNoHelperIsProbed() =
        runTest {
            device.sdk = 33
            source.helper = helper
            val surfaces = surfaces()

            assertEquals(
                unavailable(
                    SurfaceUnavailableReason.API_TOO_OLD,
                    "agent displays need Android 14 (API 34); this device runs API 33",
                ),
                surfaces.capability.value,
            )
            assertEquals(emptyList<String>(), helper.calls)
        }

    @Test
    fun withoutAHelperItIsNotReadyAndEachNewHelperIsProbedOnce() =
        runTest {
            val surfaces = surfaces()
            val notReady = surfaces.capability.value

            connected()
            val probed = surfaces.capability.value
            source.connect(helper)
            runCurrent()
            val again = FakeHelperCore(pid = 101)
            connected(again)

            assertEquals(
                unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, "the privileged helper is not connected"),
                notReady,
            )
            assertEquals(SurfaceCapability.Available(concurrentTasks = false), probed)
            assertEquals("probed once per helper", 1, helper.calls.count { it == "probe" })
            assertEquals(listOf("probe", "createDisplay 360x720@160", "releaseDisplay 11"), helper.calls)
            assertEquals(1, again.calls.count { it == "probe" })
            assertTrue("probe frames closed", device.queues.all { it.closed })
        }

    @Test
    fun aProbeThatDoesNotPassIsProbeFailedWithWhatFailed() =
        runTest {
            val surfaces = surfaces()
            val steps =
                listOf("ime" to "refused", ProbeKeys.Step.DISPLAY to ProbeKeys.RESULT_OK, "lock" to "unreadable")
            helper.probeReport = ProbeReport(false, steps)
            connected()
            val failed = surfaces.capability.value
            val silent = FakeHelperCore(pid = 101).apply { probeReport = ProbeReport(false, emptyList()) }
            connected(silent)
            val unexplained = surfaces.capability.value
            val gone = FakeHelperCore(pid = 102).apply { fail = "the helper is gone" }
            connected(gone)

            assertEquals(unavailable(SurfaceUnavailableReason.PROBE_FAILED, "ime: refused; lock: unreadable"), failed)
            assertEquals(probeFailed("the helper's probe did not pass"), unexplained)
            assertEquals(probeFailed("probe: the helper is gone"), surfaces.capability.value)
            assertEquals("no probe display after a failed probe", listOf("probe"), helper.calls)
        }

    @Test
    fun theProbeFailsWhenAccessibilityDoesNotSeeAWindowOnTheProbeDisplay() =
        runTest {
            val unseen = FakeHost().apply { showWindow = { ProbeOverlay.Shown {} } }
            val refused = FakeHost().apply { showWindow = { ProbeOverlay.Refused("BadTokenException: not trusted") } }
            val cases =
                listOf(
                    null to "accessibility: the service is not connected",
                    refused to
                        "accessibility: the service could not put a window on the probe display: " +
                        "BadTokenException: not trusted",
                    unseen to
                        "accessibility: no window shows on a display the helper created within 2000 ms " +
                        "(this system may hide other displays from accessibility)",
                )
            val surfaces = surfaces()
            val wrong = ArrayList<String>()
            for ((index, case) in cases.withIndex()) {
                device.host = case.first
                val probing = FakeHelperCore(pid = 200 + index)
                connected(probing)
                // The probe runs on the background scope, which advanceUntilIdle leaves alone.
                testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs + 1)
                runCurrent()
                val expected = unavailable(SurfaceUnavailableReason.PROBE_FAILED, case.second)
                if (surfaces.capability.value != expected) wrong += "${case.second}: ${surfaces.capability.value}"
                if (probing.released != listOf(11)) wrong += "${case.second}: released ${probing.released}"
            }

            assertEquals(emptyList<String>(), wrong)
            assertTrue("every probe display's frames closed", device.queues.all { it.closed })
        }

    @Test
    fun aProbeRecordsHowManyWindowsAccessibilitySawOnTheProbeDisplayAndAfterHowLong() =
        runTest {
            val host = FakeHost()
            val show = host.showWindow
            // The window shows 120 ms after it is added; the probe looks every 50 ms.
            host.showWindow = { displayId ->
                var overlay: ProbeOverlay? = null
                backgroundScope.launch {
                    delay(120)
                    overlay = show(displayId)
                }
                ProbeOverlay.Shown { (overlay as? ProbeOverlay.Shown)?.close() }
            }
            device.host = host
            val surfaces = surfaces()
            connected()
            testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs)
            runCurrent()

            assertEquals(SurfaceCapability.Available(concurrentTasks = false), surfaces.capability.value)
            assertEquals(
                "probe display 11: 1 window(s) seen by accessibility after 150 ms",
                surfaces.lastWindowCheck,
            )
            assertTrue("the probe window is removed", host.windowsOn(11).isEmpty())
        }

    @Test
    fun theMainDisplayIsNeverTheProbeDisplayNorAnAgentDisplay() =
        runTest {
            val host = FakeHost()
            val shownOn = ArrayList<Int>()
            val show = host.showWindow
            host.showWindow = { displayId -> show(displayId).also { shownOn += displayId } }
            device.host = host
            helper.createAnswer = Display.DEFAULT_DISPLAY
            val surfaces = surfaces()
            connected()
            val probe = surfaces.capability.value
            val later = FakeHelperCore(pid = 101)
            connected(later)
            later.createAnswer = Display.DEFAULT_DISPLAY
            val allocation = surfaces.agentDisplay(task)

            assertEquals(
                probeFailed("accessibility: the helper gave the main display (0) as the probe display"),
                probe,
            )
            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the helper gave the main display (0) as the agent display",
                ),
                allocation,
            )
            assertEquals("windows shown on", listOf(11), shownOn)
            assertEquals("only the probe display, never the main one", listOf(11), helper.released + later.released)
            assertNull(surfaces.displayOf(task))
        }

    @Test
    fun aProbeDisplayTheHelperDoesNotCreateFailsTheProbe() =
        runTest {
            helper.createAnswer = DisplayResult.FAILED
            val surfaces = surfaces()
            connected()

            assertEquals(
                probeFailed("accessibility: the helper did not create the probe display (-1)"),
                surfaces.capability.value,
            )
            assertTrue(device.queues.single().closed)
        }

    @Test
    fun severalDisplaysAtOnceAllowConcurrentTasks() =
        runTest {
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()

            assertEquals(SurfaceCapability.Available(concurrentTasks = true), surfaces.capability.value)
        }

    // agentDisplay (C2, C7)

    @Test
    fun aTaskGetsADisplayShapedLikeTheMainOneOnceAndTheSameOneAgain() =
        runTest {
            val surfaces = surfaces()
            connected()
            device.main = DisplayShape(3120, 1440, 560)

            val first = surfaces.agentDisplay(task)
            val again = surfaces.agentDisplay(task)

            assertEquals(SurfaceAllocation.Ready(SurfaceRef(12, SurfaceKind.AGENT)), first)
            assertEquals(first, again)
            assertEquals(1, helper.calls.count { it == "createDisplay 1080x2340@420" })
            assertEquals(SurfaceKind.AGENT, surfaces.displayOf(task)?.ref?.kind)
        }

    @Test
    fun eachTaskHasItsOwnDisplayUpToTheLimit() =
        runTest {
            val two = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()

            val a = two.ready(task)
            val b = two.ready(other)

            assertEquals(listOf(12, 13), listOf(a.displayId, b.displayId))
        }

    @Test
    fun beyondTheLimitASecondTaskGetsNoDisplayRatherThanTheFirstOne() =
        runTest {
            val one = surfaces()
            connected()
            one.ready(task)

            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the limit of 1 agent display(s) at once is reached",
                ),
                one.agentDisplay(other),
            )
        }

    @Test
    fun aDisplayThatIsRefusedFailsOrNeverAppearsIsCreateFailedAndCleanedUp() =
        runTest {
            val surfaces = surfaces()
            connected()
            val wrong = ArrayList<String>()
            val cases =
                listOf(
                    DisplayResult.REFUSED to "the helper refused to create the display",
                    DisplayResult.FAILED to "creating the display failed in the helper",
                    null to "display 12 did not appear within 2000 ms",
                )
            for ((answer, why) in cases) {
                helper.createAnswer = answer
                device.exists = { false }
                val made = surfaces.agentDisplay(task)
                val expected = SurfaceAllocation.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, why)
                if (made != expected) wrong += "$why: $made"
                if (!device.queues.last().closed) wrong += "$why: frames left open"
            }

            assertEquals(emptyList<String>(), wrong)
            assertEquals("only the display that was made is released", listOf(11, 12), helper.released)
        }

    @Test
    fun withoutACapabilityTheReasonIsReturnedAndAHelperThatStopsAnsweringIsNotReady() =
        runTest {
            val surfaces = surfaces()
            val none = surfaces.agentDisplay(task)
            connected()
            helper.onCall = { if (it.startsWith("createDisplay")) helper.fail = "the helper is gone" }

            val dying = surfaces.agentDisplay(task)

            assertEquals(
                SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_HELPER),
                none,
            )
            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                    "createDisplay 1080x2340@420: the helper is gone",
                ),
                dying,
            )
        }

    // release (C3) and mutes (D13)

    @Test
    fun releaseFreesTheDisplayItsFramesAndItsMutesOnce() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.maps")
            val mutedBefore = helper.muted.toMap()

            surfaces.release(task)
            surfaces.release(task)

            assertEquals(mapOf("com.mail" to true, "com.maps" to true), mutedBefore)
            assertEquals(mapOf("com.mail" to false, "com.maps" to false), helper.muted)
            assertEquals(listOf(11, display.displayId), helper.released)
            assertTrue(device.queues.last().closed)
            assertNull(surfaces.displayOf(task))
        }

    @Test
    fun anAppShownOnTheMainDisplayIsUnmutedAndForgottenOutsideAHandoff() =
        runTest {
            val surfaces = surfaces()
            connected()
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.maps")

            surfaces.shownOnMain("com.mail")
            surfaces.shownOnMain("com.other")
            surfaces.release(task)

            assertEquals(
                listOf(
                    "setAudioMuted com.mail true",
                    "setAudioMuted com.maps true",
                    "setAudioMuted com.mail false",
                    "setAudioMuted com.maps false",
                ),
                helper.calls.filter { it.startsWith("setAudioMuted") },
            )
        }

    @Test
    fun duringAHandoffAnAppShownOnTheMainDisplayIsStillMutedAgainOnTheTakeBack() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)

            surfaces.shownOnMain("com.mail")
            surfaces.takeBack(ticket)

            assertEquals(mapOf("com.mail" to true), helper.muted)
        }

    // A helper that goes (C3, mutation 10)

    @Test
    fun aNewHelperTakesTheOldDisplaysAwayAndReleaseOnlyForgetsThem() =
        runTest {
            val surfaces = surfaces()
            val lost = ArrayList<TaskId>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { surfaces.lost.collect { lost += it } }
            connected()
            val old = surfaces.ready(task)
            val next = FakeHelperCore(pid = 101).apply { nextDisplay = 40 }

            connected(next)
            val again = surfaces.agentDisplay(task)
            surfaces.release(task)

            assertEquals(listOf(task), lost)
            assertTrue("the old frames closed", device.queues[1].closed)
            assertEquals(SurfaceAllocation.Ready(SurfaceRef(41, SurfaceKind.AGENT)), again)
            assertEquals("the old helper is not asked to release", listOf(11), helper.released)
            assertEquals(listOf(40, 41), next.released)
            assertEquals(12, old.displayId)
        }

    @Test
    fun aHelperThatDisconnectsTakesItsDisplaysAndHandoffsWithIt() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)

            source.connect(null)
            runCurrent()

            assertEquals("the helper that made the agent display is gone", unavailableBy { surfaces.takeBack(ticket) })
            assertEquals(
                "the helper that made the agent display is gone",
                unavailableBy { surfaces.handToUser(task, HandoffKind.LOGIN) },
            )
            assertNull(surfaces.displayOf(task))
        }

    // handToUser (C4, C10, C14)

    @Test
    fun aHandoffMovesTheTopAppToTheMainDisplayAndLiftsItsMutes() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77

            val ticket = surfaces.handToUser(task, HandoffKind.PAYMENT)

            assertEquals(HandoffTicket(task, HandoffKind.PAYMENT, display, "77"), ticket)
            assertEquals(77, helper.top[0])
            assertEquals(mapOf("com.mail" to false), helper.muted)
        }

    @Test
    fun aSecondHandoffOrOneWithNothingToMoveFailsBeforeAnythingMoves() =
        runTest {
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()
            val first = surfaces.ready(task)
            val second = surfaces.ready(other)
            helper.top[first.displayId] = 77
            helper.top[second.displayId] = 78
            surfaces.handToUser(task, HandoffKind.LOGIN)
            val moves = helper.calls.count { it.startsWith("moveTask") }

            val busy = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) }
            surfaces.release(task)
            helper.top.remove(second.displayId)
            val empty = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) }
            val none = unavailableBy { surfaces.handToUser(TaskId("t3"), HandoffKind.LOGIN) }

            assertEquals("another app is with the user; one handoff at a time", busy)
            assertEquals("no app is open on the agent display", empty)
            assertEquals("the task has no agent display", none)
            assertEquals(moves, helper.calls.count { it.startsWith("moveTask") })
        }

    @Test
    fun aRefusedMoveIsUnavailableOnlyWhileTheAppIsStillOnTop() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            helper.top[display.displayId] = 77
            helper.move = { _, _ -> false }

            val stayed = failure { surfaces.handToUser(task, HandoffKind.LOGIN) }
            helper.move = { _, _ -> false.also { helper.top[display.displayId] = 78 } }
            val unclear = failure { surfaces.handToUser(task, HandoffKind.LOGIN) }
            helper.onCall = { if (it.startsWith("moveTask")) helper.fail = "the helper is gone" }
            val unanswered = failure { surfaces.handToUser(task, HandoffKind.LOGIN) }

            assertTrue(stayed is ScreenUnavailableException)
            assertEquals("the helper did not move the app to the main display", stayed.message)
            assertFalse("not known to be unmoved", unclear is ScreenUnavailableException)
            assertFalse("not known to be unmoved", unanswered is ScreenUnavailableException)
        }

    /**
     * Hands over with a cancellation that lands while the helper moves, from a caller on [io] or on
     * another dispatcher; what the caller got, whether the app moved, and whether the move was
     * recorded (its ticket takes it back).
     */
    private suspend fun TestScope.cancelledDuringTheMove(callerOnIo: Boolean): String {
        val io = StandardTestDispatcher(testScheduler)
        val surfaces = surfaces(io = io)
        connected()
        val display = surfaces.ready(task)
        helper.top[display.displayId] = 77
        var got: HandoffTicket? = null
        lateinit var caller: Job
        helper.onCall = { if (it.startsWith("moveTask")) caller.cancel() }
        caller =
            launch(if (callerOnIo) io else EmptyCoroutineContext) {
                got = surfaces.handToUser(task, HandoffKind.LOGIN)
            }
        caller.join()
        helper.onCall = {}
        val moved = helper.top[0] == 77
        val back = surfaces.takeBack(HandoffTicket(task, HandoffKind.LOGIN, display, "77"))
        return "got ${got?.token}, cancelled ${caller.isCancelled}, moved $moved, back on ${back.displayId}"
    }

    @Test
    fun aCancellationDuringTheMoveStillRecordsTheMove() =
        runTest {
            assertEquals("got null, cancelled true, moved true, back on 12", cancelledDuringTheMove(callerOnIo = false))
        }

    @Test
    fun aCancellationDuringTheMoveStillGivesACallerOnIoItsTicket() =
        runTest {
            assertEquals("got 77, cancelled true, moved true, back on 12", cancelledDuringTheMove(callerOnIo = true))
        }

    // takeBack (C5, C8)

    @Test
    fun aTakeBackMovesTheAppBackWaitsForItOnTopAndMutesItAgain() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            // The task shows on top 300 ms after the move.
            helper.move = { taskId, displayId ->
                backgroundScope.launch {
                    delay(300)
                    helper.top[displayId] = taskId
                }
                true
            }

            val back = surfaces.takeBack(ticket)

            assertEquals(display, back)
            assertEquals(300, testScheduler.currentTime)
            assertEquals(mapOf("com.mail" to true), helper.muted)
        }

    @Test
    fun aTakeBackThatFailsIsUnavailableAndSpendsTheTicket() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            val wrong = ArrayList<String>()
            val cases =
                listOf<Pair<String, () -> Unit>>(
                    "the helper did not move the app back to the agent display" to { helper.move = { _, _ -> false } },
                    "the app was not back on top of the agent display within 2000 ms" to {
                        helper.move = { _, _ -> true }
                    },
                    "moveTask 77 12: the helper is gone" to {
                        helper.onCall = { if (it.startsWith("moveTask 77 12")) helper.fail = "the helper is gone" }
                    },
                )
            val moveForReal = helper.move
            for ((why, breakIt) in cases) {
                helper.move = moveForReal
                helper.top.clear()
                helper.top[display.displayId] = 77
                val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
                breakIt()
                val failed = unavailableBy { surfaces.takeBack(ticket) }
                helper.fail = null
                helper.onCall = {}
                val again = unavailableBy { surfaces.takeBack(ticket) }
                if (failed != why) wrong += "$why: $failed"
                if (again != NOT_OPEN) wrong += "$why spent: $again"
            }

            assertEquals(emptyList<String>(), wrong)
        }

    @Test
    fun aTicketOfAnotherTaskOrDisplayIsRefusedWithoutAMove() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            val moves = helper.calls.count { it.startsWith("moveTask") }

            val forged =
                listOf(
                    ticket.copy(token = "78"),
                    ticket.copy(token = "not a task"),
                    ticket.copy(from = SurfaceRef(99, SurfaceKind.AGENT)),
                    ticket.copy(task = other),
                ).map { unavailableBy { surfaces.takeBack(it) } }

            assertEquals(
                listOf(
                    NOT_OPEN,
                    NOT_OPEN,
                    NOT_OPEN,
                    "the task has no agent display",
                ),
                forged,
            )
            assertEquals(moves, helper.calls.count { it.startsWith("moveTask") })
            assertEquals(display, surfaces.takeBack(ticket))
        }

    // Configuration and shape (design §3.5)

    @Test
    fun theAgentDisplayIsPortraitTheSameSizeInDpAndAtMostTheWidthAllowed() {
        assertEquals(DisplayShape(1080, 2340, 420), DisplayShape.agentFor(DisplayShape(1440, 3120, 560), 1080))
        assertEquals(DisplayShape(1080, 2340, 420), DisplayShape.agentFor(DisplayShape(3120, 1440, 560), 1080))
        assertEquals(DisplayShape(720, 1600, 320), DisplayShape.agentFor(DisplayShape(720, 1600, 320), 1080))
        assertEquals(DisplayShape(64, 4096, 60), DisplayShape.agentFor(DisplayShape(10, 9000, 10), 1080))
    }

    @Test
    fun aBadConfigurationFailsWhenItIsBuilt() {
        val bad =
            listOf(
                { SurfaceConfig(maxDisplays = 0) },
                { SurfaceConfig(maxWidthPx = 63) },
                { SurfaceConfig(maxWidthPx = 4_097) },
                { SurfaceConfig(pollMs = 0) },
                { SurfaceConfig(appearWaitMs = 50) },
                { SurfaceConfig(takeBackWaitMs = 10) },
                { SurfaceConfig(probeWindowWaitMs = 49) },
            )
        val accepted = bad.withIndex().filter { (_, make) -> runCatching(make).isSuccess }.map { it.index }

        assertEquals(emptyList<Int>(), accepted)
        SurfaceConfig(maxDisplays = 2, maxWidthPx = 64, pollMs = 1)
    }

    private companion object {
        const val NO_HELPER = "the privileged helper is not connected"
        const val NOT_OPEN = "this handoff is not open: taken back already, or not this task's"
    }
}
