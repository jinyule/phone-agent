package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.CHAT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.MAIL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.core.ports.SnapshotOptions
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A move back cut short (WP14 C r4 K3, Codex's C r3 S2): once the caller is cancelled, or a local
 * read throws, no other spill is read again nor moved; the one moved before is muted still; the
 * spills not tried are left to the next look in their window.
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

/** A fault injected into the local read before a move (not an [IllegalStateException]: a cancellation is one). */
private class LocalReadFault : RuntimeException("the local read")
