package dev.phoneagent.app.server

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.McpAudit
import dev.phoneagent.core.storage.FileStoragePort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The computer's tasks of the server's latest start, which the user's pause and allow go to: each
 * start's tasks take the place of those before, the pause they carry (one still waiting for their
 * lock too) read, and a pause or an allow at the same time from another thread goes to the new
 * tasks.
 */
class LatestTasksTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val threads = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + threads)
    private val audit by lazy { McpAudit(FileStoragePort(folder.root.toPath(), threads)) }
    private val latest = LatestTasks()

    @After
    fun cancel() {
        scope.cancel()
        threads.close()
    }

    private val launchesNothing =
        object : ClientLauncher {
            override suspend fun launch(model: ChatModel): ClientLaunch? = null

            override fun withdraw(launch: ClientLaunch): Unit = error("nothing is launched")
        }

    private fun tasks(
        pausedAtStart: Boolean,
        launcher: ClientLauncher = launchesNothing,
    ) = ClientTasks(launcher, scope, audit, pausedAtStart = pausedAtStart)

    /** The next start's tasks, built as [LatestTasks.next] asks; returns them and what it asked. */
    private fun next(): Pair<ServerTasks, Boolean> {
        var asked: Boolean? = null
        val made = latest.next { paused -> tasks(paused).also { asked = paused } }
        return made to checkNotNull(asked)
    }

    @Test
    fun beforeTheFirstStartNothingIsPausedOrAllowedAndItBeginsUnpaused() {
        runBlocking { latest.pause() }
        latest.allow()
        val (first, asked) = next()
        assertFalse("not paused at the start", asked)
        assertFalse(first.paused)
    }

    @Test
    fun aPauseAndAnAllowGoToTheTasksOfTheLatestStartAndTheNextBeginsAsTheyAre() {
        val (first, _) = next()
        val (second, unpaused) = next()
        assertFalse(unpaused)
        runBlocking { latest.pause() }
        assertTrue("the latest tasks paused", second.paused)
        assertTrue(second.tasks.paused.value)
        assertFalse("not those before", first.paused)
        val (third, paused) = next()
        assertTrue("begun paused", paused)
        assertTrue(third.tasks.paused.value)
        latest.allow()
        assertFalse("the latest tasks allowed at once", third.paused)
        assertTrue("not those before", second.paused)
        val (_, allowed) = next()
        assertFalse("begun unpaused once allowed", allowed)
    }

    @Test
    fun aPauseStillWaitingForTheLatestTasksLockCountsForTheNextStart() {
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val holding =
            object : ClientLauncher {
                // Asked under the tasks' lock: holds it until released.
                override suspend fun launch(model: ChatModel): ClientLaunch? {
                    entered.countDown()
                    release.await()
                    return null
                }

                override fun withdraw(launch: ClientLaunch): Unit = error("nothing is launched")
            }
        val first = latest.next { tasks(it, holding) }
        val call = scope.launch { first.tasks.submit(observeCall()) }
        assertTrue("the call holds the tasks' lock", entered.await(WAIT_S, TimeUnit.SECONDS))
        val queued = LinkedBlockingQueue<Runnable>()
        val held = CoroutineScope(Executor { queued.put(it) }.asCoroutineDispatcher())
        val pausing = held.launch(start = CoroutineStart.UNDISPATCHED) { latest.pause() }
        assertTrue("the pause waits for the lock", first.tasks.pausePending)
        assertFalse("not through yet", first.tasks.paused.value)
        try {
            val (second, asked) = next()
            assertTrue("begun paused by the pause waiting", asked)
            assertTrue(second.tasks.paused.value)
        } finally {
            release.complete(Unit)
            runBlocking { withTimeout(WAIT_S * 1_000) { call.join() } }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
            while (!pausing.isCompleted && System.nanoTime() < deadline) {
                queued.poll(POLL_MS, TimeUnit.MILLISECONDS)?.run()
            }
        }
        assertTrue("the pause went through on the tasks before", pausing.isCompleted && first.tasks.paused.value)
    }

    /**
     * The next start's tasks while [act] runs on another thread from the moment the start read the
     * tasks before, which begin paused when [firstPaused]: built once [act] waits for the lock, or
     * is done. Returns them and whether they were built paused.
     */
    private fun nextWhile(
        firstPaused: Boolean,
        act: () -> Unit,
    ): Pair<ServerTasks, Boolean> {
        latest.next { tasks(firstPaused) }
        val acted = CountDownLatch(1)
        val actor =
            Thread {
                act()
                acted.countDown()
            }
        var asked: Boolean? = null
        val made =
            latest.next { paused ->
                asked = paused
                actor.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
                while (acted.count > 0 && actor.state != Thread.State.BLOCKED) {
                    assertTrue("the act waits or is done in time", System.nanoTime() < deadline)
                    Thread.sleep(1)
                }
                tasks(paused)
            }
        actor.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertFalse("the act is done", actor.isAlive)
        return made to checkNotNull(asked)
    }

    @Test
    fun aPauseWhileTheNextStartBuildsItsTasksGoesToThem() {
        val (made, asked) = nextWhile(firstPaused = false) { runBlocking { latest.pause() } }
        assertFalse("read before the pause", asked)
        assertTrue("the pause reached the new tasks", made.paused)
    }

    @Test
    fun anAllowWhileTheNextStartBuildsItsTasksGoesToThem() {
        val (made, asked) = nextWhile(firstPaused = true) { latest.allow() }
        assertTrue("read before the allow", asked)
        assertFalse("the allow reached the new tasks", made.paused)
    }

    private companion object {
        const val WAIT_S = 10L
        const val POLL_MS = 10L
    }
}
