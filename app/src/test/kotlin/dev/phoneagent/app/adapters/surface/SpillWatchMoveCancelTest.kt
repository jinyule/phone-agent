@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.OwnLaunch
import dev.phoneagent.app.adapters.screen.ScreenSystem
import dev.phoneagent.app.adapters.screen.UserTaps
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.CHAT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.MAIL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.SnapshotOptions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A move back cut short (WP14 C r4 K3, Codex's C r3 S2): once the caller is cancelled, or a local
 * read throws, no other spill is read again nor moved; the one moved before is muted still; the
 * spills not tried are left to the next look in their window. So are they when the cut comes after
 * the ledger took the arrivals and before the first move (C r5 L1: Codex's C r4 S2, wp04's S1).
 * A cancellation that comes as a local read returns is seen before a start of this app is matched
 * (C r6 C6-1). A look cut short gives back its own arrivals only (C r6 C6-2). A start of this app
 * seen only during the first move is matched by the read again before the second, an accepted gap
 * (C r5 L6). A cancellation that comes after a check is seen by the next one: one before the
 * verdicts are given, one before a spill counts as tried; a start matched before it is seen stays
 * matched (C r7 C7-1, Codex's C r6 S1). The spill it is matched with did not count as tried: once
 * the start is revoked, the next look judges that spill again.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchMoveCancelTest {
    private val rig = SpillRig()

    /** A second spill, of [MAIL], after [SpillRig.spill]. */
    private val second = rig.spill.copy(taskId = 8, packageName = MAIL, basePackage = MAIL, at = SINCE + 400)

    private val moveFirst = "moveTask 7 $AGENT"
    private val moveSecond = "moveTask 8 $AGENT"

    init {
        rig.inner.during = {
            rig.up(rig.spill)
            rig.up(second)
        }
    }

    /**
     * An action whose caller is cancelled at the [at]-th read of the accessibility connection (1 the
     * watch's start, 2 the verdicts', after the ledger took the arrivals, 3 the display's events for
     * the move back, 4 the read again before the first move), then a snapshot in the same window:
     * the moves of the action, and all the moves.
     */
    private suspend fun TestScope.movesCancelledAtRead(at: Int): Pair<List<String>, List<String>> {
        var caller: Job? = null
        var reads = 0
        val watch =
            rig.watch(this) {
                reads++
                if (reads == at) caller?.cancel()
                rig.host
            }
        val acting = launch { watch.act(rig.tap, null) }
        caller = acting
        acting.join()
        assertEquals("the action cancelled", true, acting.isCancelled)
        val cut = rig.moves.toList()

        rig.system.now = SINCE + 500
        watch.snapshot(SnapshotOptions())

        return cut to rig.moves
    }

    /** The watch over [SpillRig.inner] as [SpillRig.watch] makes it, with [system] and [helper] for the rig's. */
    private fun TestScope.watch(
        system: ScreenSystem,
        helper: HelperCore,
    ): SpillWatch {
        rig.inner.clock = { testScheduler.currentTime }
        val held = HeldDisplay(helper, AGENT, rig.held.frames)
        val options = SpillWatch.Options(io = StandardTestDispatcher(testScheduler))
        return SpillWatch(rig.inner, held, { rig.host }, system, options)
    }

    /**
     * Two tasks of [CHAT], 7 and 8, judged spills; this app's start of [CHAT] before both is made
     * only as task 7 moves, and then the caller is cancelled when [cancel]. Then a snapshot in the
     * same window.
     */
    private suspend fun TestScope.startSeenDuringTheFirstMove(cancel: Boolean): StartSeenLate {
        rig.inner.during = {
            rig.up(rig.spill.copy(at = SINCE + 200))
            rig.up(rig.spill.copy(taskId = 8, at = SINCE + 400))
        }
        var caller: Job? = null
        rig.helper.onCall = { call ->
            if (call == moveFirst) {
                rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
                if (cancel) caller?.cancel()
            }
        }
        val watch = rig.watch(this)
        var effect: ActionOutcome.Effect? = null
        val acting = launch { effect = watch.act(rig.tap, null).effect }
        caller = acting
        acting.join()
        assertEquals("the action cancelled", cancel, acting.isCancelled)
        val cut = rig.moves.toList()

        rig.system.now = SINCE + 500
        watch.snapshot(SnapshotOptions())

        return StartSeenLate(effect, cut, rig.moves.toList())
    }

    @Test
    fun anAcceptedGapAStartSeenOnlyDuringTheFirstMoveIsMatchedWithTheSecondSpillOfItsApp() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 N3, its finding K5 pinned as it is (C r5 L6, phase1 §3.8): by the first
            // arrival rule the start is task 7's, moved before the start was seen; the read again
            // before task 8 matches it with task 8, which is left with the user.
            val run = startSeenDuringTheFirstMove(cancel = false)

            assertEquals(StartSeenLate(ActionOutcome.Effect.OPENED_FOR_USER, listOf(moveFirst), listOf(moveFirst)), run)
        }

    @Test
    fun aCallerCancelledAfterTheLedgerTookTheArrivalsLeavesBothSpillsToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 S1, cancelled in the verdicts.
            assertEquals(emptyList<String>() to listOf(moveFirst, moveSecond), movesCancelledAtRead(2))
        }

    @Test
    fun aCallerCancelledAtTheReadOfTheDisplaysEventsLeavesBothSpillsToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 S1, cancelled as the move back starts.
            assertEquals(emptyList<String>() to listOf(moveFirst, moveSecond), movesCancelledAtRead(3))
        }

    @Test
    fun aCallerCancelledAtTheFirstReadAgainBeforeAMoveLeavesBothSpillsToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // wp04's control: the cut within the move loop, so already in C r4.
            assertEquals(emptyList<String>() to listOf(moveFirst, moveSecond), movesCancelledAtRead(4))
        }

    @Test
    fun aReadThatThrowsAfterTheLedgerTookTheArrivalsLeavesBothSpillsToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 S1: the verdicts' read throws; the fault goes on to the caller.
            val fault = LocalReadFault()
            var reads = 0
            var failing = true
            val watch =
                rig.watch(this) {
                    reads++
                    if (failing && reads == 2) throw fault
                    rig.host
                }

            val thrown =
                try {
                    watch.act(rig.tap, null)
                    null
                } catch (expected: LocalReadFault) {
                    // The injected fault, as the caller gets it (a copy, its stack recovered).
                    expected
                }

            assertEquals(fault.message, thrown?.message)
            assertEquals(emptyList<String>(), rig.moves)

            failing = false
            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
        }

    @Test
    fun aVerdictsCutShortGivesBackItsOwnArrivalsNotOneAnEarlierLookLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // wp04's C r5 N1, its probe MZ1 (C r6 C6-2): the act leaves task 7 of CHAT with the user,
            // who tapped it. Task 8 of MAIL comes up, and the user taps another app until the tap on
            // CHAT is no longer kept. The next look's verdicts read throws; the look after it judges
            // task 8 again, not task 7.
            rig.inner.during = {
                rig.up(rig.spill)
                rig.userTap(SINCE + 350, CHAT)
            }
            val fault = LocalReadFault()
            var reads = 0
            var failAt = -1
            val watch =
                rig.watch(this) {
                    reads++
                    if (reads == failAt) throw fault
                    rig.host
                }
            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, watch.act(rig.tap, null).effect)
            rig.up(second)
            repeat(UserTaps.KEPT) { rig.userTap(SINCE + 450 + it, OTHER) }
            rig.system.now = SINCE + 500
            failAt = reads + 1

            val thrown =
                try {
                    watch.snapshot(SnapshotOptions())
                    null
                } catch (expected: LocalReadFault) {
                    // The injected fault, as the caller gets it (a copy, its stack recovered).
                    expected
                }

            assertEquals(fault.message, thrown?.message)
            assertEquals(emptyList<String>(), rig.moves)

            watch.snapshot(SnapshotOptions())

            assertEquals("task 7, left with the user, moved", listOf(moveSecond), rig.moves)
        }

    @Test
    fun aCallerCancelledAsTheMoveBackWatchesTheDisplayLeavesBothSpillsToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // Codex's candidatesAreRetriedIfCancellationPreventsEntryIntoTheMoveLoop.
            val watch = rig.watch(this)
            val caller = launch { watch.act(rig.tap, null) }
            rig.host.onEvents = { caller.cancel() }

            caller.join()

            assertEquals(true, caller.isCancelled)
            assertEquals(emptyList<String>(), rig.moves)

            rig.host.onEvents = {}
            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
        }

    @Test
    fun aCallerCancelledWhileATakenAppIsUnmutedLeavesTheSpillsToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // Codex's cancellationDuringUnmuteStillLeavesSpillsForTheNextSameWindowLook: task 42,
            // moved back before, is taken from the agent display among the two spills.
            rig.held.muteMoved(42, listOf(TAKEN))
            rig.inner.during = {
                rig.up(rig.spill.copy(taskId = 42, packageName = TAKEN, from = AGENT, at = SINCE + 250))
                rig.up(rig.spill)
                rig.up(second)
            }
            val unmute = "setAudioMuted $TAKEN false"
            val watch = rig.watch(this)
            val caller = launch { watch.act(rig.tap, null) }
            rig.helper.onCall = { if (it == unmute) caller.cancel() }

            caller.join()

            assertEquals(true, caller.isCancelled)
            assertEquals(false, rig.helper.muted[TAKEN])
            assertEquals(emptyList<String>(), rig.moves)

            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals("unmuted once", 1, rig.helper.calls.count { it == unmute })
            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
        }

    @Test
    fun aCallerCancelledWhileTheFirstSpillMovesMovesNoOtherAndMutesTheFirst() =
        runTest(timeout = 30.seconds) {
            // Codex's cancellingDuringTheFirstMoveLeavesItsMuteButSkipsTheSecondMove.
            val watch = rig.watch(this)
            val caller = launch { watch.act(rig.tap, null) }
            rig.helper.onCall = { if (it == moveFirst) caller.cancel() }

            caller.join()

            assertEquals(true, caller.isCancelled)
            assertEquals(listOf(moveFirst), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)
        }

    @Test
    fun aSpillNotTriedForACancelIsMovedByTheNextLookInItsWindow() =
        runTest(timeout = 30.seconds) {
            val watch = rig.watch(this)
            val caller = launch { watch.act(rig.tap, null) }
            rig.helper.onCall = { if (it == moveFirst) caller.cancel() }
            caller.join()
            assertEquals("the move back cut short", listOf(moveFirst), rig.moves)

            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
            assertEquals(mapOf(CHAT to true, MAIL to true), rig.helper.muted)
        }

    @Test
    fun aCallerCancelledWhileTheFirstSpillMovesDoesNotReadTheNextOneAgain() =
        runTest(timeout = 30.seconds) {
            // Codex's C r4 cancellationDuringOneMovePreventsTheNextCandidateFromBeingRead (C r5 L7):
            // the check before the read again, not only the one before the move.
            var afterFirst = false
            var readsAfterFirst = 0
            val watch =
                rig.watch(this) {
                    if (afterFirst) readsAfterFirst++
                    rig.host
                }
            val caller = launch { watch.act(rig.tap, null) }
            rig.helper.onCall = {
                if (it == moveFirst) {
                    afterFirst = true
                    caller.cancel()
                }
            }

            caller.join()

            assertEquals(true, caller.isCancelled)
            assertEquals(listOf(moveFirst), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)
            assertEquals("the connection read again after the cancel", 0, readsAfterFirst)
        }

    @Test
    fun aCallerCancelledWhileTheFirstSpillMovesLeavesAStartSeenThenToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 record K3 (C r5 L7): cancelled as task 7 moves, the start seen then is not
            // matched by a read again before task 8; the next look judges both again, oldest first,
            // matches the start with task 7 and moves task 8 back. Not cancelled, it is the accepted
            // gap (anAcceptedGapAStartSeenOnlyDuringTheFirstMoveIsMatchedWithTheSecondSpillOfItsApp).
            val run = startSeenDuringTheFirstMove(cancel = true)

            assertEquals(StartSeenLate(null, listOf(moveFirst), listOf(moveFirst, moveSecond)), run)
        }

    @Test
    fun aCallerCancelledWhileTheNextSpillIsReadAgainDoesNotMoveIt() =
        runTest(timeout = 30.seconds) {
            // The read is of local state only; the cancel comes from another thread meanwhile.
            var caller: Job? = null
            var reading = false
            val watch =
                rig.watch(this) {
                    if (reading) caller?.cancel()
                    rig.host
                }
            rig.helper.onCall = { if (it == moveFirst) reading = true }
            val acting = launch { watch.act(rig.tap, null) }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals(listOf(moveFirst), rig.moves)
        }

    @Test
    fun aCallerCancelledAsTheVerdictsReadTheConnectionMatchesNoStartAndLeavesTheSpillToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // Codex's C r5 S1 aVerdictReadCutBeforeItsResultLeavesTheArrivalToTheNextLook (C r6 C6-1):
            // the read returns as the caller is cancelled. The action does not return, and the start
            // of CHAT is not matched with task 7: it still vouches for another arrival of its app.
            val start = rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
            rig.inner.during = { rig.up(rig.spill) }
            var caller: Job? = null
            var reads = 0
            val watch =
                rig.watch(this) {
                    reads++
                    if (reads == 2) caller?.cancel()
                    rig.host
                }
            var effect: ActionOutcome.Effect? = null
            val acting = launch { effect = watch.act(rig.tap, null).effect }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals("the effect returned", null, effect)
            assertEquals(emptyList<String>(), rig.moves)
            val another = rig.spill.copy(taskId = 9, at = SINCE + 450, seq = 9)
            assertEquals(
                "the start matched by the cut look",
                true,
                rig.host.userTaps.launchedForUser(another, rig.helper.pid, SurfaceConfig().ownLaunchValidMs),
            )

            // The start failed: the next look in the window judges task 7 again and moves it back.
            rig.host.userTaps.revoke(start)
            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst), rig.moves)
        }

    @Test
    fun aCallerCancelledAsTheVerdictsAreJudgedGivesNoVerdictAndLeavesTheSpillToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // Codex's C r6 S1 cancellationAfterTheVerdictReadPreventsAnEffectAndReopensTheArrival (C r7
            // C7-1): the caller is cancelled after the check once the local reads return, as the
            // verdicts are judged (this app's package is read); the check before they are given sees
            // it. The action does not return, and task 7, matched with this app's start of CHAT, is
            // not taken as judged: the start failed, and the next look in the window moves it back.
            val start = rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
            rig.inner.during = { rig.up(rig.spill) }
            var caller: Job? = null
            val system =
                object : ScreenSystem by rig.system {
                    override val ownPackage: String
                        get() {
                            caller?.cancel()
                            return rig.system.ownPackage
                        }
                }
            val watch = watch(system, rig.helper)
            var effect: ActionOutcome.Effect? = null
            val acting = launch { effect = watch.act(rig.tap, null).effect }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals("the effect returned", null, effect)
            assertEquals(emptyList<String>(), rig.moves)

            rig.host.userTaps.revoke(start)
            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst), rig.moves)
        }

    @Test
    fun aCallerCancelledAsTheSpillIsMatchedBeforeItsMoveDoesNotMoveIt() =
        runTest(timeout = 30.seconds) {
            // Codex's C r6 S1 cancellationDuringMoveMatchingKeepsTheMoveUntried (C r7 C7-1): the caller
            // is cancelled after the check before task 7 is matched with a start of this app, as the
            // helper's pid is read for the match; the check before task 7 counts as tried sees it.
            // Task 7 is neither moved nor muted, and the next look in the window moves it back.
            rig.inner.during = { rig.up(rig.spill) }
            var caller: Job? = null
            var pidReads = 0
            val helper =
                object : HelperCore by rig.helper {
                    override val pid: Int
                        get() {
                            pidReads++
                            if (pidReads == 2) caller?.cancel()
                            return rig.helper.pid
                        }
                }
            val watch = watch(rig.system, helper)
            val acting = launch { watch.act(rig.tap, null) }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals("the pid read for the verdicts, then before the move", 2, pidReads)
            assertEquals(emptyList<String>(), rig.moves)
            assertEquals(emptyMap<String, Boolean>(), rig.helper.muted)

            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)
        }

    @Test
    fun aStartMatchedBeforeTheCancelIsSeenStaysMatchedWithTheSpillLeftToTheNextLook() =
        runTest(timeout = 30.seconds) {
            // Codex's C r6 S1 aStartMatchedDuringTheCancelledRereadStillVouchesOnTheNextLook, the
            // checks' bound (C r7 C7-1): tasks 7 and 8 of CHAT; task 7 moved, a start of CHAT that
            // fits both is made as the helper's pid is read for task 8's match, after the check
            // before it, and the caller is cancelled then. The check before task 8 counts as tried
            // sees it: task 8 is not moved, and the next look judges it again. The start stays
            // matched with task 8 and vouches for it: task 8 is left. Cancelled before the check
            // before the match, the next look matches the start with task 7 and moves task 8 back
            // (aCallerCancelledAsTheNextSpillIsReadAgainMatchesNoStartWithIt).
            rig.inner.during = {
                rig.up(rig.spill)
                rig.up(rig.spill.copy(taskId = 8, at = SINCE + 400))
            }
            var caller: Job? = null
            var pidReads = 0
            val helper =
                object : HelperCore by rig.helper {
                    override val pid: Int
                        get() {
                            pidReads++
                            if (pidReads == 4) {
                                rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
                                caller?.cancel()
                            }
                            return rig.helper.pid
                        }
                }
            val watch = watch(rig.system, helper)
            val acting = launch { watch.act(rig.tap, null) }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals("the pid read for two verdicts, then before two moves", 4, pidReads)
            assertEquals(listOf(moveFirst), rig.moves)

            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals("task 8 left with the user", listOf(moveFirst), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)
        }

    @Test
    fun aSpillMatchedBeforeTheCancelIsSeenIsJudgedAgainOnceItsStartIsRevoked() =
        runTest(timeout = 30.seconds) {
            // As above: tasks 7 and 8 of CHAT; task 7 moved, a start of CHAT that fits both is made
            // as the helper's pid is read for task 8's match, after the check before it, and the
            // caller is cancelled then. Task 8 did not count as tried, matched or not: once the
            // start failed and is revoked, the next look in the window judges task 8 again, with no
            // start to vouch for it, and moves it back.
            rig.inner.during = {
                rig.up(rig.spill)
                rig.up(rig.spill.copy(taskId = 8, at = SINCE + 400))
            }
            var caller: Job? = null
            var start: OwnLaunch? = null
            var pidReads = 0
            val helper =
                object : HelperCore by rig.helper {
                    override val pid: Int
                        get() {
                            pidReads++
                            if (pidReads == 4) {
                                start = rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
                                caller?.cancel()
                            }
                            return rig.helper.pid
                        }
                }
            val watch = watch(rig.system, helper)
            val acting = launch { watch.act(rig.tap, null) }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals("the pid read for two verdicts, then before two moves", 4, pidReads)
            assertEquals(listOf(moveFirst), rig.moves)

            rig.host.userTaps.revoke(checkNotNull(start))
            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals("task 8 judged again without the start", listOf(moveFirst, moveSecond), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)
        }

    @Test
    fun aCallerCancelledAsTheNextSpillIsReadAgainMatchesNoStartWithIt() =
        runTest(timeout = 30.seconds) {
            // Codex's C r5 S1 aMoveRereadCutBeforeMatchingDoesNotConsumeAStartForTheLaterTask (C r6
            // C6-1): tasks 7 and 8 of CHAT; task 7 moved, a start of CHAT that fits both is made as
            // task 8 is read again, and the caller is cancelled then. The start is not matched with
            // task 8: the next look matches it with task 7, oldest first, and moves task 8 back.
            rig.inner.during = {
                rig.up(rig.spill)
                rig.up(rig.spill.copy(taskId = 8, at = SINCE + 400))
            }
            var caller: Job? = null
            var reads = 0
            val watch =
                rig.watch(this) {
                    reads++
                    if (reads == 5) {
                        rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
                        caller?.cancel()
                    }
                    rig.host
                }
            val acting = launch { watch.act(rig.tap, null) }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals(listOf(moveFirst), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)

            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
        }

    @Test
    fun aRefusedMoveTriedBeforeACancelIsNotTriedAgainByTheNextLook() =
        runTest(timeout = 30.seconds) {
            // Codex's C r4 aRefusedMoveAlreadyAttemptedIsNotTriedAgainAfterCancellation (C r5 L9):
            // the helper refuses to move task 7 as the caller is cancelled; task 7 was tried, task 8
            // was not, and only task 8 is left to the next look.
            val normalMove = rig.helper.move
            var caller: Job? = null
            rig.helper.move = { task, display ->
                if (task == 7) {
                    caller?.cancel()
                    false
                } else {
                    normalMove(task, display)
                }
            }
            val watch = rig.watch(this)
            val acting = launch { watch.act(rig.tap, null) }
            caller = acting

            acting.join()

            assertEquals(true, acting.isCancelled)
            assertEquals(listOf(moveFirst), rig.moves)
            assertEquals(emptyMap<String, Boolean>(), rig.helper.muted)

            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
            assertEquals(mapOf(MAIL to true), rig.helper.muted)
        }

    @Test
    fun aSpillNotTriedForAReadThatThrewIsMovedByTheNextLookInItsWindow() =
        runTest(timeout = 30.seconds) {
            // Codex's throwingFromTheSecondLocalReadPropagatesAndLeavesTheSecondArrivalJudged: the
            // fault goes on to the caller, and the second spill is no longer taken as judged.
            val fault = LocalReadFault()
            var failing = false
            val watch =
                rig.watch(this) {
                    if (failing) throw fault
                    rig.host
                }
            rig.helper.onCall = { if (it == moveFirst) failing = true }

            val thrown =
                try {
                    watch.act(rig.tap, null)
                    null
                } catch (expected: LocalReadFault) {
                    // The injected fault, as the caller gets it (a copy, its stack recovered).
                    expected
                }

            assertEquals(fault.message, thrown?.message)
            assertEquals(listOf(moveFirst), rig.moves)
            assertEquals(mapOf(CHAT to true), rig.helper.muted)

            failing = false
            rig.system.now = SINCE + 500
            watch.snapshot(SnapshotOptions())

            assertEquals(listOf(moveFirst, moveSecond), rig.moves)
            assertEquals(mapOf(CHAT to true, MAIL to true), rig.helper.muted)
        }
}

/** An action with a start seen only during its first move: its [effect], its [cut] moves, and [all] the moves. */
private data class StartSeenLate(
    val effect: ActionOutcome.Effect?,
    val cut: List<String>,
    val all: List<String>,
)

/** A fault injected into a local read (not an [IllegalStateException]: a cancellation is one). */
private class LocalReadFault : RuntimeException("the local read")

/** An app moved back before, taken from the agent display by the user. */
private const val TAKEN = "com.taken"

/** An app the user taps in, neither spill's. */
private const val OTHER = "com.other"
