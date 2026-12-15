package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.protocol.http.ToolServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor

/**
 * The user's pause of the computer outlives a start of the server anew (its port, its screenshots
 * or its pairing changed, or the setting turned off and on): the next start is paused too, so the
 * computer's `task_run`, and its phone tools, are refused until the user allows it again; a pause
 * asked for, or the computer allowed again, while a start closes or its port is taken counts for
 * the next start too.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerPauseRestartTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot()

    /** Set to hold the next closing once its server ended its connections, until [letClose]. */
    @Volatile
    private var holdClosing = false
    private val closingHeld = CountDownLatch(1)
    private val letClose = CompletableDeferred<Unit>()

    /** Set to have the next starts find their port taken. */
    @Volatile
    private var portTaken = false

    private val parts =
        object : ServerParts() {
            override fun listen(
                server: ToolServer,
                scope: CoroutineScope,
            ): InetSocketAddress {
                if (portTaken) throw IOException("test: the port is taken")
                return super.listen(server, scope)
            }

            override suspend fun closed(server: ToolServer) {
                super.closed(server)
                if (holdClosing) {
                    closingHeld.countDown()
                    letClose.await()
                }
            }
        }
    private val hub = ToolServerHub(context, store, slot, parts = parts)
    private val serving = Serving(hub)
    private val port = freePort()
    private val paused = ClientTexts().paused

    @Before
    fun listening() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
        serving.start()
        awaitListening(port)
    }

    @After
    fun stop() {
        letClose.complete(Unit)
        serving.close()
    }

    private fun listeningOn(port: Int): ServerState.Listening? =
        (hub.state.value as? ServerState.Listening)?.takeIf { it.port == port }

    /** Waits until the server listens on [port], paused or not. */
    private fun awaitListening(port: Int) {
        awaitUntil("listening on $port") { listeningOn(port) != null }
    }

    private fun taskRun(
        port: Int,
        token: String = TOKEN,
    ) = toolCall(port, token, TaskTools.RUN, """{"prompt":"open settings"}""")

    /**
     * The computer's `task_run` on [port] with [token] is refused as paused, and asks the slot for
     * nothing; so is a phone tool's call.
     */
    private fun assertRunRefusedAsPaused(
        port: Int,
        token: String = TOKEN,
    ) {
        val refused = taskRun(port, token)
        assertEquals("refused as paused: $refused", paused, refused.text())
        assertTrue(refused.isError())
        val observed = toolCall(port, token, "phone_observe", """{"reason":"test-observe"}""")
        assertEquals("a phone tool refused as paused: $observed", paused, observed.text())
        assertTrue(observed.isError())
        assertEquals("nothing asked of the slot", 0, slot.runs.size)
        assertEquals(ServerState.Listening(port, paused = true), hub.state.value)
    }

    /** Allowed again, the computer's `task_run` on [port] asks the slot for its task. */
    private fun assertRunGoesOnOnceAllowed(
        port: Int,
        token: String = TOKEN,
    ) {
        hub.allow()
        assertFalse("the tasks served allowed at once", checkNotNull(slot.served).paused)
        awaitUntil("allowed") { listeningOn(port)?.paused == false }
        val answered = taskRun(port, token)
        assertFalse("not refused as paused: $answered", answered.text() == paused)
        assertEquals("asked of the slot", 1, slot.runs.size)
    }

    private fun pauseAndRestartWith(settings: ToolServerSettings) {
        runBlocking { hub.pause() }
        awaitUntil("paused") { listeningOn(port)?.paused == true }
        store.save(settings)
        awaitListening(settings.port)
    }

    @Test
    fun aPauseOutlivesAChangeOfPort() {
        val other = freePort()
        pauseAndRestartWith(ToolServerSettings(enabled = true, port = other))
        assertRunRefusedAsPaused(other)
        assertRunGoesOnOnceAllowed(other)
    }

    @Test
    fun aPauseOutlivesAChangeOfScreenshots() {
        val before = slot.servings.get()
        pauseAndRestartWith(ToolServerSettings(enabled = true, port = port, screenshots = false))
        awaitUntil("started anew") { slot.servings.get() > before && listeningOn(port) != null }
        assertRunRefusedAsPaused(port)
        assertRunGoesOnOnceAllowed(port)
    }

    @Test
    fun aPauseIsCountedBeforeThePauseFirstSuspends() {
        val served = requireNotNull(slot.served) { "the computer's tasks are served" }
        val before = served.pauseRequests
        val queued = ArrayDeque<Runnable>()
        val held = CoroutineScope(Executor { queued.addLast(it) }.asCoroutineDispatcher())
        held.launch(start = CoroutineStart.UNDISPATCHED) { hub.pause() }
        assertEquals("counted at once, nothing dispatched yet", before + 1, served.pauseRequests)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        awaitUntil("paused") { listeningOn(port)?.paused == true }
    }

    @Test
    fun aPauseOutlivesANewPairingAndTheSettingTurnedOffAndOn() {
        val before = slot.servings.get()
        runBlocking { hub.pause() }
        awaitUntil("paused") { listeningOn(port)?.paused == true }
        store.pair(digestOf(OTHER))
        awaitUntil("started anew for the new pairing") { slot.servings.get() > before && listeningOn(port) != null }
        assertRunRefusedAsPaused(port, OTHER)
        store.save(ToolServerSettings(enabled = false, port = port))
        awaitUntil("off") { hub.state.value == ServerState.Off }
        store.save(ToolServerSettings(enabled = true, port = port))
        awaitUntil("on again") { slot.servings.get() > before + 1 && listeningOn(port) != null }
        assertRunRefusedAsPaused(port, OTHER)
        assertRunGoesOnOnceAllowed(port, OTHER)
    }

    @Test
    fun aPauseAskedForWhileTheServerClosesCountsForTheNextStart() {
        val other = freePort()
        holdClosing = true
        store.save(ToolServerSettings(enabled = true, port = other))
        awaitUntil("closing") { closingHeld.count == 0L }
        runBlocking { hub.pause() }
        letClose.complete(Unit)
        awaitListening(other)
        assertRunRefusedAsPaused(other)
        assertRunGoesOnOnceAllowed(other)
    }

    @Test
    fun allowedAgainWhileTheServerClosesTheNextStartIsNotPaused() {
        val other = freePort()
        runBlocking { hub.pause() }
        awaitUntil("paused") { listeningOn(port)?.paused == true }
        holdClosing = true
        store.save(ToolServerSettings(enabled = true, port = other))
        awaitUntil("closing") { closingHeld.count == 0L }
        hub.allow()
        letClose.complete(Unit)
        awaitListening(other)
        assertEquals(ServerState.Listening(other, paused = false), hub.state.value)
        taskRun(other)
        assertEquals("asked of the slot", 1, slot.runs.size)
    }

    /** Starts the server anew on a port that is taken, and waits until that is told. */
    private fun restartOnATakenPort() {
        portTaken = true
        val taken = freePort()
        store.save(ToolServerSettings(enabled = true, port = taken))
        awaitUntil("port taken") { hub.state.value == ServerState.PortTaken(taken) }
    }

    /** Starts the server anew on a free port, and returns it once the server listens there. */
    private fun restartOnAFreePort(): Int {
        portTaken = false
        val free = freePort()
        store.save(ToolServerSettings(enabled = true, port = free))
        awaitListening(free)
        return free
    }

    @Test
    fun aPauseAskedForWhileThePortIsTakenCountsForTheNextStart() {
        restartOnATakenPort()
        runBlocking { hub.pause() }
        val free = restartOnAFreePort()
        assertRunRefusedAsPaused(free)
        assertRunGoesOnOnceAllowed(free)
    }

    @Test
    fun allowedAgainWhileThePortIsTakenTheNextStartIsNotPaused() {
        runBlocking { hub.pause() }
        awaitUntil("paused") { listeningOn(port)?.paused == true }
        restartOnATakenPort()
        hub.allow()
        val free = restartOnAFreePort()
        assertEquals(ServerState.Listening(free, paused = false), hub.state.value)
        taskRun(free)
        assertEquals("asked of the slot", 1, slot.runs.size)
    }
}
