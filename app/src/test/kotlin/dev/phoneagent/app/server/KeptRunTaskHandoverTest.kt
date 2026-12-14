package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Where a task the computer started is handed from a start of the server to the next, on virtual
 * time with no socket: kept only for a start anew for the same pairing (not the same token
 * paired again) with the setting not turned off meanwhile, also when on again, and not taken up
 * once the store asks for another; else let go, its stop waited for before the next start
 * listens, whatever cancels the hub as it does; made the phone's own by the user's stop while
 * the server closes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class KeptRunTaskHandoverTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val computer = FakeTask(id = RUN)
    private val parts = Parts()
    private lateinit var tasks: TaskController
    private lateinit var hub: ToolServerHub

    /** What the closing start does as it keeps the task for the next ([SharedTaskSlot.serve] naming a computer). */
    private var onKept: () -> Unit = {}

    /** What is done on the next dispatch to the main thread, once, before it runs. */
    private var beforeMain: (() -> Unit)? = null

    /** What a start does once it served the slot its tasks. */
    private var onServed: () -> Unit = {}

    /** The test's thread, the hub's too. */
    private lateinit var lane: CoroutineDispatcher

    /** How many of the slot's next calls that name no computer and serve nothing fail, before it is told. */
    private var failing = 0

    /** The slot's failures so far. */
    private var failures = 0

    /** What the hub's [ToolServerHub.serve] failed with. */
    private var thrown: SlotFailure? = null

    /** What the server's service is told: [ToolServerHub.state] with [ToolServerHub.settling], as either changes. */
    private val told = mutableListOf<Pair<ServerState, Boolean>>()

    /** The slot's failure number [number]. */
    private class SlotFailure(
        val number: Int,
    ) : RuntimeException("test: the slot failed")

    private inner class Parts : FakeParts() {
        /** Holds the closing until completed, after its tasks were closed. */
        var closedGate: CompletableDeferred<Unit>? = null

        /** What the closing does once its server closed, once. */
        var whileClosing: () -> Unit = {}

        /** The closing's wake lock. */
        val awake = RecordedAwake()

        override fun closingAwake(context: Context): KeepAwake = awake

        override suspend fun closed(server: ToolServer) {
            closedGate?.await()
            whileClosing().also { whileClosing = {} }
        }
    }

    /** [tasks] as the hub's slot, telling [onKept] as a closing start keeps the task. */
    private fun slot(): SharedTaskSlot =
        object : SharedTaskSlot by tasks {
            override fun serve(
                tasks: ExternalTasks?,
                computer: Any?,
            ): Job? {
                if (failing > 0 && tasks == null && computer == null) {
                    failing--
                    throw SlotFailure(++failures)
                }
                return this@KeptRunTaskHandoverTest.tasks.serve(tasks, computer).also {
                    if (tasks == null && computer != null) onKept()
                    if (tasks != null) onServed()
                }
            }
        }

    /**
     * Serves a paired server, a task the computer started at work; the main thread is a dispatcher
     * of its own when [ownMain] says so, which [beforeMain] runs ahead of. The caller cancels it.
     */
    private fun TestScope.serving(ownMain: Boolean = false): Job {
        store.save(ON)
        store.pair(digestOf(TOKEN))
        tasks = TaskController(backgroundScope) { _, _ -> computer.started }
        lane = StandardTestDispatcher(testScheduler)
        val main =
            if (!ownMain) {
                lane
            } else {
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        beforeMain?.also { beforeMain = null }?.invoke()
                        lane.dispatch(context, block)
                    }
                }
            }
        hub = ToolServerHub(context, store, slot(), lane, main, parts)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.settling.collect { told += hub.state.value to it }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.state.collect { told += it to hub.settling.value }
        }
        val serving =
            backgroundScope.launch(lane) {
                try {
                    hub.serve()
                } catch (failure: SlotFailure) {
                    // Told by the cell that makes the slot fail.
                    thrown = failure
                }
            }
        runCurrent()
        assertEquals("listening", 1, parts.starts)
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        assertTrue(call.getCompleted() is RunStart.Started)
        assertTrue("at work", tasks.view.value.busy)
        return serving
    }

    /**
     * Asserts the task's run was told to stop as the server closed, the computer finding it no
     * more, before the next start listened; and lets it record that stop.
     */
    private fun TestScope.stoppedBeforeTheNextListens() {
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        assertNull("found no more", tasks.find(RUN))
        assertEquals("not listening before the stop", 1, parts.starts)
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        runCurrent()
        assertEquals("the phone's own", TaskOrigin.CHAT, tasks.view.value.origin)
    }

    private fun TestScope.ended(serving: Job) {
        computer.run.phase.value = Phase.Stopped(StopCause.USER)
        runCurrent()
        serving.cancel()
        runCurrent()
        assertTrue("served no more", serving.isCompleted)
    }

    @Test
    fun turnedOffAndOnAgainAsTheServerClosesTheTaskIsStopped() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            parts.closedGate = CompletableDeferred()

            store.save(ON.copy(enabled = false))
            runCurrent()
            assertTrue("closing", hub.settling.value)
            store.save(NEUTRAL)
            parts.closedGate?.complete(Unit)
            runCurrent()
            stoppedBeforeTheNextListens()
            assertEquals("listening again", 2, parts.starts)
            ended(serving)
        }

    @Test
    fun turnedOffAndOnAgainOnceTheTaskIsKeptItIsStopped() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = {
                store.save(NEUTRAL.copy(enabled = false))
                store.save(NEUTRAL)
            }

            store.save(NEUTRAL)
            runCurrent()
            stoppedBeforeTheNextListens()
            assertEquals("listening again", 2, parts.starts)
            ended(serving)
        }

    @Test
    fun turnedOffAsTheNextStartTakesTheTaskUpItIsNotTakenUp() =
        runTest(timeout = TIMEOUT) {
            val serving = serving(ownMain = true)
            val found = mutableListOf<TaskId?>()
            onServed = { found += tasks.find(RUN)?.id }
            // Saved after the hub waits for the store to change, before the start serves the slot.
            onKept = { beforeMain = { launch(lane) { store.save(NEUTRAL.copy(enabled = false)) } } }

            store.save(NEUTRAL)
            runCurrent()
            assertEquals("served once, finding nothing", listOf<TaskId?>(null), found)
            stoppedBeforeTheNextListens()
            ended(serving)
        }

    @Test
    fun turnedOffAndOnAgainAsTheNextStartTakesTheTaskUpItIsNotTakenUp() =
        runTest(timeout = TIMEOUT) {
            val serving = serving(ownMain = true)
            val found = mutableListOf<TaskId?>()
            onServed = { found += tasks.find(RUN)?.id }
            // Saved after the hub waits for the store to change, before the start serves the slot.
            onKept = {
                beforeMain = {
                    launch(lane) {
                        store.save(NEUTRAL.copy(enabled = false))
                        store.save(NEUTRAL)
                    }
                }
            }

            store.save(NEUTRAL)
            runCurrent()
            assertEquals("served once, finding nothing", listOf<TaskId?>(null), found)
            stoppedBeforeTheNextListens()
            ended(serving)
        }

    @Test
    fun aKeptTaskLetGoThatDoesNotStopIsLeftBehindInTheClosingsTime() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = { store.save(NEUTRAL.copy(enabled = false)) }

            store.save(NEUTRAL)
            runCurrent()
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            assertTrue("waiting for its stop", hub.settling.value)
            advanceTimeBy(SHUTDOWN_MS - 1)
            runCurrent()
            assertTrue("still waiting", hub.settling.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(ServerState.Off, hub.state.value)
            assertFalse("left behind", hub.settling.value)
            assertFalse("let go", parts.awake.held)
            assertFalse("not recorded", computer.run.phase.value is Phase.Stopped)
            ended(serving)
        }

    @Test
    fun theSameTokenPairedAgainAsTheTaskIsKeptStopsItBeforeTheNextListens() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = { store.pair(digestOf(TOKEN)) }

            store.save(NEUTRAL)
            runCurrent()
            stoppedBeforeTheNextListens()
            assertEquals("listening again", 2, parts.starts)
            ended(serving)
        }

    @Test
    fun theSameTokenPairedAgainStopsTheTask() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()

            store.pair(digestOf(TOKEN))
            runCurrent()
            stoppedBeforeTheNextListens()
            assertEquals("listening again", 2, parts.starts)
            ended(serving)
        }

    @Test
    fun theServiceGoneBeforeTheMainThreadLetsGoOfTheKeptTaskItIsStillStopped() =
        runTest(timeout = TIMEOUT) {
            val serving = serving(ownMain = true)
            onKept = {
                store.save(NEUTRAL.copy(enabled = false))
                beforeMain = { serving.cancel() }
            }

            store.save(NEUTRAL)
            runCurrent()
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            assertNull("found no more", tasks.find(RUN))
            assertTrue("waiting for its stop", hub.settling.value)
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertTrue("served no more", serving.isCompleted)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        }

    @Test
    fun aKeptTaskTheSlotFailsToLetGoIsLetGoAsTheHubEnds() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = {
                store.save(NEUTRAL.copy(enabled = false))
                failing = 1
            }
            told.clear()

            store.save(NEUTRAL)
            runCurrent()
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            assertNull("found no more", tasks.find(RUN))
            assertTrue("waiting for its stop", hub.settling.value)
            assertEquals("still closing since it began: $told", listOf(true), told.map { it.second }.distinct())
            assertEquals("held awake since the closing", 0, parts.awake.releases)
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertTrue("served no more", serving.isCompleted)
            assertEquals("the failure went on", 1, thrown?.number)
            assertFalse(hub.settling.value)
            assertFalse("let go", parts.awake.held)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        }

    @Test
    fun aKeptTaskTheSlotNeverLetsGoEndsTheClosingWithTheFirstFailure() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = {
                store.save(NEUTRAL.copy(enabled = false))
                failing = 2
            }

            store.save(NEUTRAL)
            runCurrent()
            assertTrue("served no more", serving.isCompleted)
            assertFalse("the closing over", hub.settling.value)
            assertFalse("let go", parts.awake.held)
            assertEquals("the first failure goes on", 1, thrown?.number)
            assertEquals("the later one added to it", listOf(2), thrown?.suppressed?.map { (it as SlotFailure).number })
            // Served again while off: the closing given up is not held, nor its task let go, anew.
            val again = backgroundScope.launch(lane) { hub.serve() }
            runCurrent()
            assertEquals("not let go again", emptyList<StopCause>(), computer.run.stops)
            assertFalse("no closing held anew", hub.settling.value)
            assertFalse(parts.awake.held)
            again.cancel()
            ended(serving)
        }

    @Test
    fun theUsersStopAsTheServerClosesMakesTheTaskThePhonesOwn() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            parts.whileClosing = { tasks.stop() }

            store.save(NEUTRAL)
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertNull("the next server does not find it", tasks.find(RUN))
            assertEquals("not listening before the stop", 1, parts.starts)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals("listening again", 2, parts.starts)
            assertNull(tasks.find(RUN))
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            ended(serving)
        }

    @Test
    fun theUsersStopAsTheServerIsTurnedOffIsWaitedForBeforeTheServerIsOff() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            parts.whileClosing = { tasks.stop() }

            store.save(ON.copy(enabled = false))
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertNull("found no more", tasks.find(RUN))
            assertTrue("waiting for its stop", hub.settling.value)
            assertTrue("held awake meanwhile", parts.awake.held)
            assertFalse("never off and settled before the stop: $told", ServerState.Off to false in told)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(ServerState.Off, hub.state.value)
            assertFalse(hub.settling.value)
            assertFalse("let go", parts.awake.held)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            serving.cancel()
        }

    @Test
    fun turnedOnAgainWhileTheKeptTaskIsLetGoTheServerIsNeverToldOff() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = { store.save(NEUTRAL.copy(enabled = false)) }

            store.save(NEUTRAL)
            runCurrent()
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            assertTrue("waiting for its stop", hub.settling.value)
            store.save(NEUTRAL)
            runCurrent()
            val from = told.size
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertFalse("never off once on again: ${told.drop(from)}", ServerState.Off to false in told.drop(from))
            assertEquals("listening again", 2, parts.starts)
            ended(serving)
        }

    @Test
    fun turnedOffAsTheTaskIsKeptThePageIsToldOffWhileItsStopIsWaitedFor() =
        runTest(timeout = TIMEOUT) {
            val serving = serving()
            onKept = { store.save(NEUTRAL.copy(enabled = false)) }

            store.save(NEUTRAL)
            runCurrent()
            assertTrue("waiting for its stop", hub.settling.value)
            assertEquals("told what is saved", ServerState.Off, hub.stateFor(store.state.value))
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertEquals(ServerState.Off, hub.stateFor(store.state.value))
            ended(serving)
        }

    @Test
    fun aStartTakesTheTokenOnlyWhileItsPairingAndTheSettingStay() {
        store.save(ON)
        store.pair(digestOf(TOKEN))
        val plan = planOf(store.state.value) as ServerPlan.Listen
        val tokens = verifierFor(store, plan)
        assertTrue(tokens.verify(TOKEN))
        assertFalse("another token", tokens.verify(OTHER))
        store.save(NEUTRAL)
        assertTrue("screenshots changed", tokens.verify(TOKEN))
        store.save(NEUTRAL.copy(port = NEUTRAL.port + 1))
        assertTrue("the port changed", tokens.verify(TOKEN))

        store.save(NEUTRAL.copy(enabled = false))
        assertFalse("turned off", tokens.verify(TOKEN))
        store.save(NEUTRAL)
        assertFalse("turned off and on again", tokens.verify(TOKEN))
        val next = planOf(store.state.value) as ServerPlan.Listen
        val nextTokens = verifierFor(store, next)
        assertTrue("the next start's", nextTokens.verify(TOKEN))

        // A start made after the setting was turned off once: turned off a second time is another computer too.
        store.save(NEUTRAL.copy(enabled = false))
        store.save(NEUTRAL)
        assertFalse("turned off and on a second time", nextTokens.verify(TOKEN))
        assertNull("no start anew for it", restartFor(next, store.state.value))
        assertNull("not taken up", next.computerIn(store.state.value))
    }

    @Test
    fun aStartAnewIsForTheSameComputerOnlyWhileItsPairingAndTheSettingStay() {
        store.save(ON)
        store.pair(digestOf(TOKEN))
        val plan = planOf(store.state.value) as ServerPlan.Listen
        store.save(NEUTRAL)
        assertNotNull("screenshots changed", restartFor(plan, store.state.value))

        store.pair(digestOf(TOKEN))
        assertNull("the same token paired again", restartFor(plan, store.state.value))

        store.save(ON)
        val again = planOf(store.state.value) as ServerPlan.Listen
        store.save(NEUTRAL.copy(enabled = false))
        store.save(NEUTRAL)
        assertNull("turned off and on again", restartFor(again, store.state.value))
    }
}

private val ON = ToolServerSettings(enabled = true)
private val NEUTRAL = ON.copy(screenshots = false)
private val RUN = TaskId("run-1")
private val TIMEOUT = 10.seconds
