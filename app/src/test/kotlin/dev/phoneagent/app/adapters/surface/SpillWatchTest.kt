@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/**
 * With a fake helper and port in virtual time, checks that the watch collects the arrivals the
 * judge needs and acts on its verdicts around actions, late arrivals and handoffs.
 * [dev.phoneagent.app.adapters.screen.SpillJudgeTest] covers which arrivals count as spills.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchTest {
    private val helper = FakeHelperCore()
    private val host = FakeHost()
    private val system = TestSystem().apply { now = SINCE }
    private val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
    private val inner = FakeAgentPort(AGENT)

    /** A new task of [CHAT] on top of the main display while the action runs: a spill. */
    private val spill =
        MainArrival(
            7,
            CHAT,
            0,
            at = SINCE + 300,
            from = SpillJudge.NEW,
            sameTask = false,
            standard = true,
            now = 0,
            seq = 0,
        )

    private val tap = UiAction.Tap(Target.Point(500, 500))

    private fun TestScope.watch(
        config: SurfaceConfig = SurfaceConfig(),
        display: HeldDisplay = held,
    ): SpillWatch {
        inner.clock = { testScheduler.currentTime }
        val options = SpillWatch.Options(config = config, io = StandardTestDispatcher(testScheduler))
        return SpillWatch(inner, display, { host }, system, options)
    }

    /** While the next action runs, [arrivals] come up on the main display, the last one on top. */
    private fun comingUp(vararg arrivals: MainArrival) {
        inner.during = {
            helper.arrivals += arrivals
            arrivals.lastOrNull()?.let { helper.top[FakeHelperCore.MAIN_DISPLAY] = it.taskId }
        }
    }

    private fun userTap(
        at: Long,
        pkg: String?,
    ) = host.userTaps.offer(A11yEvent(SpillJudge.MAIN, AccessibilityEvent.TYPE_VIEW_CLICKED, pkg, null, at = at))

    /** [inner], its actions' outcomes noting a late read that did not finish (NO_CHANGE, its first read). */
    private val lateUnfinished =
        object : ScreenPort by inner {
            override suspend fun act(
                action: UiAction,
                on: SnapshotId?,
                judged: SnapshotId?,
                check: ActionCheck,
            ): ActionOutcome =
                inner.act(action, on, judged, check).copy(
                    effect = ActionOutcome.Effect.NO_CHANGE,
                    notes = setOf(OutcomeNote.LATE_READ_UNFINISHED),
                )
        }

    @Test
    fun aScreenReadAgainAfterTheMoveBackDropsTheNoteOnTheActionsUnfinishedLateRead() =
        runTest {
            comingUp(spill)
            inner.clock = { testScheduler.currentTime }
            val options = SpillWatch.Options(io = StandardTestDispatcher(testScheduler))

            val outcome = SpillWatch(lateUnfinished, held, { host }, system, options).act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(SnapshotId("r1"), outcome.after?.id)
            assertEquals("read after the move back", emptySet<OutcomeNote>(), outcome.notes)
        }

    @Test
    fun anAppLeftOnTheMainDisplayKeepsTheNoteOnTheActionsUnfinishedLateRead() =
        runTest {
            comingUp(spill)
            val during = inner.during
            inner.during = {
                during()
                userTap(SINCE + 400, CHAT)
            }
            inner.clock = { testScheduler.currentTime }
            val options = SpillWatch.Options(io = StandardTestDispatcher(testScheduler))

            val outcome = SpillWatch(lateUnfinished, held, { host }, system, options).act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
            assertEquals("not read again", setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
        }

    @Test
    fun aScreenReadAgainAfterTheMoveBackKeepsANoteThatIsNotAboutTheActionsReadBack() =
        runTest {
            comingUp(spill)
            inner.clock = { testScheduler.currentTime }
            val options = SpillWatch.Options(io = StandardTestDispatcher(testScheduler))
            // A cold launch the helper did not confirm: a fact of the launch, not of its read back.
            val notRestarted =
                object : ScreenPort by inner {
                    override suspend fun launch(target: LaunchTarget): ActionOutcome =
                        inner.launch(target).copy(notes = setOf(OutcomeNote.NOT_RESTARTED))
                }

            val outcome =
                SpillWatch(notRestarted, held, { host }, system, options).launch(LaunchTarget.App(MAIL, cold = true))

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(SnapshotId("r1"), outcome.after?.id)
            assertEquals("read after the move back", setOf(OutcomeNote.NOT_RESTARTED), outcome.notes)
        }

    @Test
    fun anAppThatCameUpOnTheMainDisplayDuringAnActionIsMovedBackMutedAndTheScreenReadAgain() =
        runTest {
            comingUp(spill)

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("moveTask 7 $AGENT"), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(7, helper.top[AGENT])
            assertEquals(listOf(CHAT), held.mutes())
            assertEquals(true, helper.muted[CHAT])
            // The action's screen was read at FULL; the one read again is at the same detail.
            assertEquals(listOf("act", "snapshot FULL r1"), inner.calls)
            assertEquals(SnapshotId("r1"), outcome.after?.id)
            assertNull("another app is on the display: no diff against the screen before", outcome.diff)
        }

    @Test
    fun aSpillUnderAnotherAppsPageMutesThatPageAndTheAppTheTaskWasStartedWith() =
        runTest {
            // The app's first page asks for a permission: the system's dialog is on top of its task.
            comingUp(spill.copy(packageName = PERMISSIONS, basePackage = CHAT))

            watch().act(tap, null, judged = null)

            assertEquals(listOf(PERMISSIONS, CHAT), held.mutes())
            assertEquals(true, helper.muted[PERMISSIONS])
            assertEquals(true, helper.muted[CHAT])
        }

    @Test
    fun anAppWhosePageIsOnTopOfItsOwnTaskIsMutedOnce() =
        runTest {
            comingUp(spill.copy(basePackage = CHAT))

            watch().act(tap, null, judged = null)

            assertEquals(listOf(CHAT), held.mutes())
            assertEquals(1, helper.calls.count { it.startsWith("setAudioMuted $CHAT") })
        }

    @Test
    fun aLaunchIsWatchedLikeAnAction() =
        runTest {
            comingUp(spill)

            val outcome = watch().launch(LaunchTarget.App(MAIL, cold = false))

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("launch", "snapshot FULL r1"), inner.calls)
        }

    @Test
    fun theWatchAndTheTapsRecordedLastTheConfiguredWindowFromTheActionsStart() =
        runTest {
            watch(SurfaceConfig(spillWindowMs = 2_500)).act(tap, null, judged = null)

            assertEquals(listOf(2_500), helper.watches)
            assertEquals("the watch opens before the action", "watchMainScreen 2500", helper.calls.first())
            userTap(SINCE + 2_500, OTHER)
            userTap(SINCE + 2_501, OTHER)
            assertEquals(listOf(SpillJudge.Tap(SINCE + 2_500, OTHER)), host.userTaps.recent())
        }

    @Test
    fun withNothingNewOnTheMainDisplayTheOutcomeIsTheActions() =
        runTest {
            val outcome = watch().act(tap, null, judged = null)

            assertEquals(inner.done, outcome)
            assertEquals(listOf("watchMainScreen 6000", "mainArrivals $SINCE"), helper.calls)
        }

    @Test
    fun anActionGoesToTheDisplaysPortWithTheScreensItWasPlannedAndAllowedOn() =
        runTest {
            watch().act(tap, SnapshotId("s1"), SnapshotId("s2"))

            assertEquals(listOf(SnapshotId("s1") to SnapshotId("s2")), inner.planned)
        }

    @Test
    fun anArrivalBeforeTheActionStartedIsNotLookedAt() =
        runTest {
            helper.arrivals += spill.copy(at = SINCE - 1)
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 7

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun anAppTheUserOpenedByTappingTheMainDisplayIsNotMoved() =
        runTest {
            comingUp(spill)
            val during = inner.during
            inner.during = {
                userTap(SINCE + 100, OTHER)
                during()
            }

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(emptyList<String>(), held.mutes())
        }

    @Test
    fun aHomeAppComingUpIsNotMovedBack() =
        runTest {
            system.homes = setOf(OTHER)
            comingUp(spill.copy(packageName = OTHER))

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun thisAppComingUpIsNotMovedBack() =
        runTest {
            comingUp(spill.copy(packageName = system.ownPackage))

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun theUserTappingTheAppThatCameUpLeavesItThereAndTellsTheModel() =
        runTest {
            comingUp(spill)
            val during = inner.during
            inner.during = {
                during()
                userTap(SINCE + 400, CHAT)
            }

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
            assertSame("the action's own screen and diff", inner.done.after, outcome.after)
            assertEquals(inner.done.diff, outcome.diff)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(emptyList<String>(), held.mutes())
        }

    @Test
    fun aPageOpenedInTheAppTheUserIsUsingIsLeftThereAndTellsTheModel() =
        runTest {
            // The user's app is on top of the main display when the action starts.
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            comingUp(spill.copy(taskId = 3, from = SpillJudge.MAIN, sameTask = true))

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun openedForTheUserWinsOverAMoveBack() =
        runTest {
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            comingUp(spill.copy(taskId = 3, from = SpillJudge.MAIN, sameTask = true, at = SINCE + 200), spill)

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
            assertEquals(listOf("moveTask 7 $AGENT"), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(SnapshotId("r1"), outcome.after?.id)
            assertNull(outcome.diff)
        }

    @Test
    fun theUserTakingAnAppOfTheAgentDisplayOnlyUnmutesIt() =
        runTest {
            held.mute(MAIL)
            // From recents, or from the launcher: the system brings the agent's task to the user.
            comingUp(spill.copy(taskId = 9, packageName = MAIL, from = AGENT))

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(emptyList<String>(), held.mutes())
            assertEquals(false, helper.muted[MAIL])
        }

    @Test
    fun theUserTakingAnAppUnderAnotherAppsPageUnmutesTheAppTheTaskWasStartedWith() =
        runTest {
            held.mute(MAIL)
            comingUp(spill.copy(taskId = 9, packageName = PERMISSIONS, basePackage = MAIL, from = AGENT))

            watch().act(tap, null, judged = null)

            assertEquals(emptyList<String>(), held.mutes())
            assertEquals(false, helper.muted[MAIL])
        }

    @Test
    fun anotherTaskOfTheAgentsAppTheUserOpensOnTheMainDisplayLeavesItMuted() =
        runTest {
            held.mute(MAIL)
            // A new task of the app, opened by the user from the launcher: not the agent's task taken.
            comingUp(spill.copy(packageName = MAIL))
            val during = inner.during
            inner.during = {
                userTap(SINCE + 100, OTHER)
                during()
            }

            watch().act(tap, null, judged = null)

            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(listOf(MAIL), held.mutes())
            assertEquals(emptyList<String>(), helper.calls.filter { it == "setAudioMuted $MAIL false" })
        }

    @Test
    fun anAppTakenThatWasNotMutedForTheTaskIsNotUnmuted() =
        runTest {
            // Muted by another task's display, or not at all: not this display's to unmute.
            comingUp(spill.copy(taskId = 9, packageName = MAIL, from = AGENT))

            watch().act(tap, null, judged = null)

            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("setAudioMuted") })
        }

    /**
     * An action longer than the window and the helper's grace after it (20 s), during which task 7
     * comes up on the main display; by its end the helper answers the task on [display].
     */
    private fun longActionWithASpillOn(display: Int) {
        inner.during = {
            helper.arrivals += spill
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 7
            helper.on[7] = display
            system.now = SINCE + 20_000
        }
    }

    @Test
    fun aSpillStillOnTheMainDisplayAfterALongActionIsMovedBack() =
        runTest {
            longActionWithASpillOn(SpillJudge.MAIN)

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 7 $AGENT"), helper.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun aSpillOnAnotherDisplayByTheEndOfALongActionIsLeftThere() =
        runTest {
            longActionWithASpillOn(OTHER_AGENT)

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), helper.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun aSpillTheHelperDidNotMoveIsNotSpilledBack() =
        runTest {
            helper.move = { _, _ -> false }
            comingUp(spill)

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(inner.done, outcome)
            assertEquals(emptyList<String>(), held.mutes())
        }

    @Test
    fun theAppMovedBackIsWaitedForOnTopAndTheDisplayToSettleBeforeTheScreenIsReadAgain() =
        runTest {
            helper.move = { _, _ -> true }
            var looks = 0
            helper.onCall = { call ->
                if (call == "topTask $AGENT" && ++looks == 3) helper.top[AGENT] = 7
            }
            comingUp(spill)
            backgroundScope.launch {
                delay(150)
                host.flow.emit(A11yEvent(AGENT, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, CHAT, null))
            }

            watch().act(tap, null, judged = null)

            assertEquals(3, looks)
            // On top after two polls (100 ms); its event at 150 ms, then 300 ms of quiet.
            assertEquals(450L, inner.readAt)
        }

    @Test
    fun anAppMovedBackThatDoesNotComeOnTopIsWaitedForAtMostTheTakeBackWait() =
        runTest {
            helper.move = { _, _ -> true }
            comingUp(spill)

            val outcome = watch(SurfaceConfig(takeBackWaitMs = 1_000)).act(tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            // The wait on top, then the settle cap of a display without events.
            assertEquals(1_000L + 3_000L, inner.readAt)
        }

    @Test
    fun aWatchTheHelperDoesNotOpenLeavesTheActionAsItIs() =
        runTest {
            comingUp(spill)
            helper.fail = "gone"

            assertEquals(inner.done, watch().act(tap, null, judged = null))
            assertEquals(listOf("act"), inner.calls)
        }

    @Test
    fun arrivalsTheHelperDoesNotGiveLeaveTheActionAsItIs() =
        runTest {
            comingUp(spill)
            helper.onCall = { call -> if (call.startsWith("mainArrivals")) helper.fail = "gone" }

            assertEquals(inner.done, watch().act(tap, null, judged = null))
        }

    @Test
    fun aMoveTheHelperDoesNotAnswerIsNoMoveBack() =
        runTest {
            comingUp(spill)
            helper.onCall = { call -> if (call.startsWith("moveTask")) helper.fail = "gone" }

            assertEquals(inner.done, watch().act(tap, null, judged = null))
            assertEquals("it was asked", listOf("moveTask 7 $AGENT"), helper.calls.filter { it.startsWith("moveTask") })
            assertEquals(emptyList<String>(), held.mutes())
        }

    @Test
    fun aScreenReadAgainWithoutTheActionsScreenIsAtTheDetailLastRead() =
        runTest {
            val watch = watch()
            watch.snapshot(SnapshotOptions(SnapshotDetail.FULL))
            inner.after = false
            comingUp(spill)

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(listOf("snapshot FULL r1", "act", "snapshot FULL r2"), inner.calls)
            assertEquals(SnapshotId("r2"), outcome.after?.id)
        }

    // Late arrivals from the previous watch window.

    /** [spill], but 2 s into the watch: after the action returned. */
    private val late = spill.copy(at = SINCE + 2_000)

    /** The first action, nothing coming up while it runs; then [arrivals] come up and it is [at] into its watch. */
    private suspend fun SpillWatch.thenComingUp(
        at: Long,
        vararg arrivals: MainArrival,
    ) {
        act(tap, null, judged = null)
        helper.arrivals += arrivals
        arrivals.lastOrNull()?.let { helper.top[FakeHelperCore.MAIN_DISPLAY] = it.taskId }
        system.now = SINCE + at
    }

    private val moves get() = helper.calls.filter { it.startsWith("moveTask") }

    @Test
    fun anAppThatCameUpAfterTheLastActionIsMovedBackAndTheNextActionIsNotDone() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Failed(LATE_SPILL), outcome.status)
            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 7 $AGENT"), moves)
            assertEquals(listOf(CHAT), held.mutes())
            // Read at the detail of the last screen the port gave, the first action's.
            assertEquals(listOf("act", "snapshot FULL r1"), inner.calls)
            assertEquals(SnapshotId("r1"), outcome.after?.id)
            assertNull(outcome.diff)
            assertEquals("the next watch opens before the late look", listOf(6_000, 6_000), helper.watches)
        }

    @Test
    fun aLaunchAfterALateSpillIsNotDoneEither() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)

            val outcome = watch.launch(LaunchTarget.App(MAIL, cold = false))

            assertEquals(ActionOutcome.Status.Failed(LATE_SPILL), outcome.status)
            assertEquals(listOf("act", "snapshot FULL r1"), inner.calls)
        }

    @Test
    fun aLookAtTheScreenAfterALateSpillIsOfTheScreenWithTheAppMovedBack() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)
            helper.onCall = { call -> if (call.startsWith("moveTask")) inner.calls += call }

            val screen = watch.snapshot(SnapshotOptions(SnapshotDetail.BRIEF))

            assertEquals(listOf("act", "moveTask 7 $AGENT", "snapshot BRIEF r1"), inner.calls)
            assertEquals(SnapshotId("r1"), screen.id)
        }

    @Test
    fun theActionAfterTheOneALateSpillStoppedIsDone() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)
            watch.act(tap, null, judged = null)

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("act", "snapshot FULL r1", "act"), inner.calls)
            assertEquals(listOf("moveTask 7 $AGENT"), moves)
        }

    @Test
    fun aLateSpillIsLookedForUntilTheWindowEnds() =
        runTest {
            val watch = watch()
            watch.thenComingUp(6_000, late)

            assertEquals(ActionOutcome.Status.Failed(LATE_SPILL), watch.act(tap, null, judged = null).status)
        }

    @Test
    fun afterTheWindowNothingIsLookedForLate() =
        runTest {
            val watch = watch()
            watch.thenComingUp(6_001, late)

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(emptyList<String>(), moves)
            assertEquals(listOf("act", "act"), inner.calls)
        }

    @Test
    fun beforeAnyActionALookChecksNothing() =
        runTest {
            helper.arrivals += late
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 7

            watch().snapshot(SnapshotOptions())

            assertEquals(emptyList<String>(), helper.calls)
        }

    @Test
    fun anAppTheUserOpenedAfterTheActionIsNotMovedLate() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)
            userTap(SINCE + 1_500, OTHER)

            assertEquals(ActionOutcome.Status.Ok, watch.act(tap, null, judged = null).status)
            assertEquals(emptyList<String>(), moves)
        }

    @Test
    fun anAppTheUserIsTappingIsLeftAndTheActionDone() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)
            userTap(SINCE + 2_500, CHAT)

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(emptyList<String>(), moves)
            assertEquals(listOf("act", "act"), inner.calls)
        }

    @Test
    fun aSpillJudgedAfterAnActionIsNotActedOnAgain() =
        runTest {
            // The helper could not move it: the next action does not try again and is done.
            helper.move = { _, _ -> false }
            comingUp(spill)
            val watch = watch()
            watch.act(tap, null, judged = null)
            inner.during = {}
            system.now = SINCE + 1_000

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("moveTask 7 $AGENT"), moves)
            assertEquals(listOf("act", "act"), inner.calls)
        }

    @Test
    fun theUserTakingTheAgentsAppAfterTheActionIsUnmutedByTheNextLook() =
        runTest {
            held.mute(MAIL)
            val watch = watch()
            watch.thenComingUp(3_000, spill.copy(taskId = 9, packageName = MAIL, from = AGENT, at = SINCE + 2_000))

            watch.snapshot(SnapshotOptions())

            assertEquals(emptyList<String>(), moves)
            assertEquals(emptyList<String>(), held.mutes())
            assertEquals(false, helper.muted[MAIL])
        }

    @Test
    fun aLateLookTheHelperDoesNotAnswerLeavesTheActionToBeDone() =
        runTest {
            val watch = watch()
            watch.thenComingUp(3_000, late)
            helper.fail = "gone"

            val outcome = watch.act(tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("act", "act"), inner.calls)
        }

    // Watch behavior during a handoff.

    @Test
    fun whileAnAppIsWithTheUserNoWatchIsOpened() =
        runTest {
            held.handed = 9
            comingUp(spill)

            val outcome = watch().act(tap, null, judged = null)

            assertEquals(inner.done, outcome)
            assertEquals(emptyList<String>(), helper.calls)
        }

    @Test
    fun whatTheUserOpensDuringAHandoffIsNotTakenForASpillOnceTheAppIsBack() =
        runTest {
            val source = FakeSource()
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(helper)
            runCurrent()
            val task = TaskId("t1")
            val display = surfaces.ready(task).displayId
            // The user's app 3 on the main display, the agent's app 9 on its own.
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            helper.top[display] = 9
            val watch = watch(display = checkNotNull(surfaces.displayOf(task)))
            watch.act(tap, null, judged = null)

            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            // With the app, the user opens app 5 and comes back to it.
            val taken = spill.copy(taskId = 9, packageName = MAIL, from = display, at = SINCE + 500)
            val back = taken.copy(from = SpillJudge.MAIN, at = SINCE + 1_500)
            helper.arrivals += listOf(taken, spill.copy(taskId = 5, at = SINCE + 1_000), back)
            system.now = SINCE + 2_000
            surfaces.takeBack(ticket)
            // App 5 shows again on the main display once the agent's app left it.
            helper.arrivals += spill.copy(taskId = 5, from = SpillJudge.MAIN, at = SINCE + 2_100)
            helper.top[FakeHelperCore.MAIN_DISPLAY] = 5
            system.now = SINCE + 2_500

            watch.snapshot(SnapshotOptions())

            assertEquals(listOf("moveTask 9 0", "moveTask 9 $display"), moves)
        }

    private companion object {
        const val AGENT = 11
        const val OTHER_AGENT = 12
        const val SINCE = 10_000L
        const val CHAT = "com.chat"
        const val MAIL = "com.mail"
        const val OTHER = "com.other"
        const val PERMISSIONS = "com.google.android.permissioncontroller"
        const val LATE_SPILL =
            "an app opened on the user's screen after the last action and was moved here; " +
                "nothing was done, observe first"
    }
}
