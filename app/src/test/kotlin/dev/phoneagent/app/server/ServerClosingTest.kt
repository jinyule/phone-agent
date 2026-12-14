package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.ClientAnswer
import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import kotlin.time.Duration.Companion.seconds

/**
 * Each start of the server closing, on virtual time with no socket: the computer's tasks are closed
 * before the connections, the next start waits until the task has ended (or for [SHUTDOWN_MS]), and
 * the slot is served the next start's tasks before it listens. The task's tool is held until
 * released, whatever stops it, as one that does not answer cancelling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ServerClosingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot().apply { claims = true }
    private val texts = ClientTexts()
    private val release = CompletableDeferred<Unit>()
    private var observed = 0
    private val observe =
        FakeTool("phone_observe") { _, _ ->
            observed++
            withContext(NonCancellable) { release.await() }
            ToolResult.ok("test-observed")
        }
    private val launched = mutableListOf<ClientLaunch>()
    private val parts = Parts()
    private lateinit var hub: ToolServerHub

    /** The app's launcher with [observe] the only tool, allowed, and its log in memory. */
    private inner class Parts :
        FakeParts({ app ->
            app.changed { launch -> held(launch).also { launched += it } }
        }) {
        /** For each start, whether the slot was served its tasks as it started listening. */
        val servedAtListen = mutableListOf<Boolean>()

        /** What closing the server does to its connections. */
        var onClose: () -> Unit = {}

        override fun listen(
            server: ToolServer,
            scope: CoroutineScope,
        ): InetSocketAddress {
            servedAtListen += slot.served != null
            return super.listen(server, scope)
        }

        override fun close(server: ToolServer) = onClose()

        /** Open until the closed server's connections have ended; ended at once unless replaced. */
        var connections = CompletableDeferred(Unit)

        override suspend fun closed(server: ToolServer) = connections.await()
    }

    private fun held(launch: ClientLaunch): ClientLaunch =
        launch.copy(
            setup =
                launch.setup.copy(
                    files = SessionFiles(InMemoryStoragePort(), StoragePath("test-run")),
                    plan = launch.setup.plan.copy(tools = listOf(observe.def)),
                    registry = ToolRegistry(listOf(observe), ToolGroup.entries),
                    policy = PolicyEngine { _, _, _ -> Verdict.Allow },
                    rules = null,
                ),
        )

    private fun TestScope.serving(): Job {
        store.save(ToolServerSettings(enabled = true))
        store.pair(digestOf(TOKEN))
        val lane = StandardTestDispatcher(testScheduler)
        hub = ToolServerHub(context, store, slot, lane, lane, parts)
        return launch(lane) { hub.serve() }
    }

    private fun served(): ClientTasks = checkNotNull(slot.served as? ServerTasks) { "no tasks served" }.tasks

    private suspend fun stops(launch: ClientLaunch): List<StopCause> =
        SessionStore
            .read(launch.setup.files)
            .records
            .map { it.event }
            .filterIsInstance<TaskStopped>()
            .map { it.cause }

    /** [tasks]' answer to a call now, without virtual time passing. */
    private suspend fun TestScope.answerNow(
        tasks: ClientTasks,
        id: Long,
    ): ClientAnswer {
        val answer = async { tasks.submit(observeCall(id)).answer() }
        runCurrent()
        assertTrue("answered without waiting", answer.isCompleted)
        return answer.await()
    }

    private fun ClientAnswer.text(): String {
        assertTrue("answered with a text, was $this", this is ClientAnswer.Result)
        return (this as ClientAnswer.Result).result.content.joinToString("") { (it as ContentBlock.Text).text }
    }

    /** A call held in [tasks]' task. */
    private suspend fun TestScope.holding(tasks: ClientTasks): ClientCall =
        tasks.submit(observeCall(1)).also {
            runCurrent()
            assertEquals("the tool holds", 1, observed)
        }

    private fun restart() = store.save(ToolServerSettings(enabled = true, screenshots = false))

    /**
     * Serves a paired server and closes it with three writes to the store: [first] while it
     * listens, [again] as the closing start lets the slot go, and [last] as soon as it has closed
     * (its closing told over), before the hub takes up a plan again. Returns once all three are
     * done; the caller cancels the job.
     */
    private fun TestScope.closedBetween(
        first: () -> Unit,
        again: () -> Unit,
        last: () -> Unit,
    ): Job {
        store.save(ToolServerSettings(enabled = true))
        store.pair(digestOf(TOKEN))
        var letGo = false
        val lettingGo =
            object : SharedTaskSlot by slot {
                override fun serve(
                    tasks: ExternalTasks?,
                    computer: Any?,
                ): Job? {
                    slot.serve(tasks, computer)
                    if (tasks == null && !letGo) {
                        letGo = true
                        again()
                    }
                    return null
                }
            }
        val lane = StandardTestDispatcher(testScheduler)
        hub = ToolServerHub(context, store, lettingGo, lane, lane, parts)
        val serving = launch(lane) { hub.serve() }
        var closed = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.settling.collect { settling ->
                if (settling) {
                    closed = true
                } else if (closed) {
                    closed = false
                    last()
                }
            }
        }
        runCurrent()
        assertEquals(ServerState.Listening(FAKE_PORT, paused = false), hub.state.value)
        val connections = CompletableDeferred<Unit>()
        parts.connections = connections
        first()
        runCurrent()
        assertTrue("closing", hub.settling.value)
        connections.complete(Unit)
        runCurrent()
        assertTrue("all three written", letGo && !closed)
        return serving
    }

    @Test
    fun theTasksAreClosedBeforeTheConnections() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                val running = holding(served())
                parts.onClose = { runBlocking { running.cancel() } }
                restart()
                runCurrent()
                release.complete(Unit)
                runCurrent()
                assertEquals("given up by the closing server", listOf(StopCause.SHUTDOWN), stops(launched.single()))
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun theNextStartWaitsUntilTheTaskBeforeHasEnded() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                val old = served()
                val oldServed = slot.served
                holding(old)
                restart()
                runCurrent()
                assertEquals(ServerState.Starting, hub.state.value)
                assertEquals("not started anew", 1, parts.starts)
                assertSame("still served", oldServed, slot.served)
                assertTrue(old.working.value)
                assertEquals("refused, and audited", texts.notRun, answerNow(old, 2).text())

                release.complete(Unit)
                runCurrent()
                assertEquals(listOf(StopCause.SHUTDOWN), stops(launched.single()))
                assertFalse(old.working.value)
                assertEquals("started anew", 2, parts.starts)
                assertNotSame(oldServed, slot.served)
                assertEquals(listOf(true, true), parts.servedAtListen)
                assertTrue("its audit closed", answerNow(old, 3) is ClientAnswer.Failed)
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun theNextStartWaitsUntilTheConnectionsBeforeHaveEnded() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                val old = served()
                val oldServed = slot.served
                val connections = CompletableDeferred<Unit>()
                parts.connections = connections
                restart()
                runCurrent()
                val over = async { old.awaitClosed() }
                runCurrent()
                assertTrue("its tasks over", over.isCompleted)
                assertEquals("not started anew", 1, parts.starts)
                assertSame("still served", oldServed, slot.served)
                assertEquals("refused, and audited", texts.notRun, answerNow(old, 1).text())

                connections.complete(Unit)
                runCurrent()
                assertNotSame("the slot let go", oldServed, slot.served)
                assertEquals("started anew", 2, parts.starts)
                assertTrue("its audit closed", answerNow(old, 2) is ClientAnswer.Failed)
            } finally {
                serving.cancelAndJoin()
            }
        }

    @Test
    fun turnedOffItIsOffWhileTheTaskBeforeEnds() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                holding(served())
                store.save(ToolServerSettings(enabled = false))
                runCurrent()
                assertEquals(ServerState.Off, hub.state.value)
                release.complete(Unit)
                runCurrent()
                assertEquals(ServerState.Off, hub.state.value)
                assertNull(slot.served)
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun turnedOffItIsToldClosingFromTheFirstAndOffWithNothingClosingOnlyAtTheEnd() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                holding(served())
                // Each state and closing told, as the server's service sees them, from before the close.
                val told = mutableListOf<Pair<ServerState, Boolean>>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    combine(hub.state, hub.settling, ::Pair).collect { told += it }
                }
                store.save(ToolServerSettings(enabled = false))
                runCurrent()
                assertTrue("closing while the task ends", hub.settling.value)
                release.complete(Unit)
                runCurrent()
                assertEquals("off at last", ServerState.Off to false, told.last())
                assertFalse(
                    "never off with nothing closing before the end: $told",
                    (ServerState.Off to false) in told.dropLast(1),
                )
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun turnedOnAgainWhileTheTaskBeforeEndsItIsToldStartingAndStartsOnceItHasEnded() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                holding(served())
                store.save(ToolServerSettings(enabled = false))
                runCurrent()
                store.save(ToolServerSettings(enabled = true))
                runCurrent()
                assertEquals("told as about to start", ServerState.Starting, hub.stateFor(store.state.value))
                assertEquals("not started before the task before has ended", 1, parts.starts)
                // Each state and closing told, as the server's service sees them.
                val told = mutableListOf<Pair<ServerState, Boolean>>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    combine(hub.state, hub.settling, ::Pair).collect { told += it }
                }

                release.complete(Unit)
                runCurrent()
                assertFalse("never off with nothing closing: $told", (ServerState.Off to false) in told)
                assertEquals("started anew", 2, parts.starts)
                assertEquals(ServerState.Listening(FAKE_PORT, paused = false), hub.stateFor(store.state.value))
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun aTaskThatDoesNotEndInTimeIsLeftBehindAndNothingQueuedInItRuns() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                val old = served()
                holding(old)
                val queued = old.submit(observeCall(2))
                val answer = async { queued.answer() }
                restart()
                runCurrent()
                assertEquals(1, parts.starts)
                advanceTimeBy(SHUTDOWN_MS + 1)
                runCurrent()
                assertEquals("started anew", 2, parts.starts)
                assertEquals(ServerState.Listening(FAKE_PORT, paused = false), hub.state.value)
                assertNotSame(old, served())
                assertTrue("answered as its server closed", answer.isCompleted)
                assertEquals(texts.notRun, answer.await().text())
                assertEquals("the queued call never ran", 1, observed)
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun turnedOffWithATaskThatDoesNotEndInTimeTheSlotIsServedNothingAllTheSame() =
        runTest(timeout = 20.seconds) {
            val serving = serving()
            try {
                runCurrent()
                holding(served())
                store.save(ToolServerSettings(enabled = false))
                runCurrent()
                assertNotNull("served while its task ends", slot.served)
                advanceTimeBy(SHUTDOWN_MS + 1)
                runCurrent()
                assertFalse("closed", hub.settling.value)
                assertNull("the task left behind, the slot is served nothing", slot.served)
            } finally {
                release.complete(Unit)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun turnedOffOnAndOffAgainAsItClosesItIsOffAtLast() =
        runTest(timeout = 20.seconds) {
            val serving =
                closedBetween(
                    first = { store.save(ToolServerSettings(enabled = false)) },
                    again = { store.save(ToolServerSettings(enabled = true)) },
                    last = { store.save(ToolServerSettings(enabled = false)) },
                )
            try {
                assertEquals(ServerState.Off, hub.state.value)
                assertEquals(ServerState.Off, hub.stateFor(store.state.value))
                assertFalse(hub.settling.value)
                assertEquals("not started anew", 1, parts.starts)
            } finally {
                serving.cancelAndJoin()
            }
        }

    @Test
    fun unpairedPairedAndUnpairedAgainFromTheShellAsItClosesItIsUnpairedAtLast() =
        runTest(timeout = 20.seconds) {
            fun shell(
                method: String,
                arg: String?,
            ) = ShellPairing(hub).answer(ShellPairing.SHELL_UID, method, arg)
            val serving =
                closedBetween(
                    first = { shell(ShellPairing.METHOD_UNPAIR, null) },
                    again = { shell(ShellPairing.METHOD_PAIR, digestOf(TOKEN)) },
                    last = { shell(ShellPairing.METHOD_UNPAIR, null) },
                )
            try {
                assertEquals(ServerState.Unpaired, hub.state.value)
                assertEquals("unpaired", status(hub).getString(ShellKeys.STATE))
                assertEquals("not started anew", 1, parts.starts)
            } finally {
                serving.cancelAndJoin()
            }
        }
}
