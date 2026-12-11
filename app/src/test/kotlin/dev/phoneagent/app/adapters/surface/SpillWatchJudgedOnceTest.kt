package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.MAIL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.SnapshotOptions
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * That each arrival the watch reads is acted on once: another arrival in the
 * millisecond of one judged before, or recorded after it with an earlier stamp, is still judged.
 * The helper stamps an arrival with the time it read before it took its log's lock.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchJudgedOnceTest {
    private val rig = SpillRig()

    /** The first action brings this app's page up on the main display at [SpillRig.spill]'s time: not a spill. */
    private suspend fun SpillWatch.ownPageFirst() {
        rig.inner.during = { rig.up(rig.spill.copy(taskId = 2, packageName = rig.system.ownPackage)) }
        act(rig.tap, null, judged = null)
        rig.inner.during = {}
    }

    /** After [ownPageFirst], task 8 spills at [at]; the screen is looked at 2 s into the watch. */
    private suspend fun SpillWatch.spillAt(at: Long) {
        ownPageFirst()
        rig.up(rig.spill.copy(taskId = 8, at = at))
        rig.system.now = SINCE + 2_000
        snapshot(SnapshotOptions())
    }

    @Test
    fun aSpillInTheMillisecondOfAnArrivalJudgedBeforeIsMovedBack() =
        runTest(timeout = 30.seconds) {
            // Task 8 spills in the millisecond of this app's page, judged before it.
            rig.watch(this).spillAt(SINCE + 300)

            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun aSpillAMillisecondAfterAnArrivalJudgedBeforeIsMovedBack() =
        runTest(timeout = 30.seconds) {
            // The control: task 8 spills a millisecond later.
            rig.watch(this).spillAt(SINCE + 301)

            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun aSpillRecordedAfterAnArrivalJudgedBeforeWithAnEarlierStampIsMovedBack() =
        runTest(timeout = 30.seconds) {
            // Task 8 is recorded after this app's page, with a stamp a millisecond earlier.
            rig.watch(this).spillAt(SINCE + 299)

            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    /** After [ownPageFirst], the user takes the agent's muted [MAIL] (task 9) at [at]; the screen is looked at. */
    private suspend fun SpillWatch.takenAt(at: Long) {
        rig.held.mute(MAIL)
        ownPageFirst()
        rig.helper.arrivals += rig.spill.copy(taskId = 9, packageName = MAIL, basePackage = MAIL, from = AGENT, at = at)
        rig.system.now = SINCE + 2_000
        snapshot(SnapshotOptions())
    }

    @Test
    fun theAgentsAppTakenInTheMillisecondOfAnArrivalJudgedBeforeIsUnmuted() =
        runTest(timeout = 30.seconds) {
            // The user takes MAIL in the millisecond of this app's page, judged before it.
            rig.watch(this).takenAt(SINCE + 300)

            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(false, rig.helper.muted[MAIL])
        }

    @Test
    fun theAgentsAppTakenAMillisecondAfterAnArrivalJudgedBeforeIsUnmuted() =
        runTest(timeout = 30.seconds) {
            // The control: the user takes MAIL a millisecond later.
            rig.watch(this).takenAt(SINCE + 301)

            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(false, rig.helper.muted[MAIL])
        }

    @Test
    fun aSpillJudgedBeforeIsNotActedOnWhenReadAgain() =
        runTest(timeout = 30.seconds) {
            // The helper could not move it; read again by the next look and the next action, it is not tried again.
            rig.helper.move = { _, _ -> false }
            rig.inner.during = { rig.up(rig.spill) }
            val watch = rig.watch(this)
            watch.act(rig.tap, null, judged = null)
            rig.inner.during = {}
            rig.system.now = SINCE + 2_000

            watch.snapshot(SnapshotOptions())
            val outcome = watch.act(rig.tap, null, judged = null)

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("act", "snapshot BRIEF r1", "act"), rig.inner.calls)
        }
}
