package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.protocol.http.ToolServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * The user's pause of the computer outlives the app's process (killed by the system, force-stopped,
 * the phone restarted, the app updated): a process made anew, with a hub and a store of its own over
 * the same files, begins paused, so the computer's `task_run` and its phone tools are refused until
 * the user allows it again; allowed, the next process is not paused. A pause is saved once it holds
 * in memory, whichever way it came; a save that fails leaves it held in memory, and is told.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerPauseProcessTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val pauseFile get() = File(context.noBackupFilesDir, "toolserver/pause.json")
    private val processes = mutableListOf<Process>()
    private val port = freePort()
    private val paused = ClientTexts().paused

    @After
    fun stop() {
        processes.forEach { it.gone() }
    }

    /**
     * One process of the app: its own store, slot and hub, over the app's files, serving once
     * [start]ed; [record] is where its hub keeps the pause.
     */
    private inner class Process(
        record: PauseRecord = PauseRecord(context.noBackupFilesDir),
    ) {
        val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
        val slot = RecordingSlot()

        /** Set to have the next starts find their port taken. */
        @Volatile
        var portTaken = false

        /** Set to hold the next closing once its server ended its connections, until [letClose]. */
        @Volatile
        var holdClosing = false
        val closingHeld = CountDownLatch(1)
        val letClose = CompletableDeferred<Unit>()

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

                override fun pauseRecord(context: Context): PauseRecord = record
            }
        val hub = ToolServerHub(context, store, slot, parts = parts)
        private val serving = Serving(hub)
        private var served = false

        init {
            processes += this
        }

        fun start() {
            served = true
            serving.start()
        }

        /** The process goes: its server is closed (the record is not touched by that). */
        fun gone() {
            letClose.complete(Unit)
            if (served) serving.close()
            served = false
        }

        fun listeningOn(port: Int): ServerState.Listening? =
            (hub.state.value as? ServerState.Listening)?.takeIf { it.port == port }

        fun awaitListening(port: Int) {
            awaitUntil("listening on $port") { listeningOn(port) != null }
        }

        /** Pauses the computer as the notification's Pause does; returns once the pause went through. */
        fun pause() {
            runBlocking { hub.pause() }
        }

        /** The hub tells it listens on [port], [paused] or not: its serving thread does, a moment after the tasks. */
        private fun awaitShown(
            port: Int,
            paused: Boolean,
        ) {
            val shown = ServerState.Listening(port, paused)
            awaitUntil("told as $shown") { hub.state.value == shown }
        }

        /** The computer's `task_run` and a phone tool's call on [port] are refused as paused. */
        fun assertRefusedAsPaused(
            port: Int,
            token: String = TOKEN,
        ) {
            val refused = toolCall(port, token, TaskTools.RUN, """{"prompt":"open settings"}""")
            assertEquals("task_run refused as paused: $refused", paused, refused.text())
            assertTrue(refused.isError())
            val observed = toolCall(port, token, "phone_observe", """{"reason":"test-observe"}""")
            assertEquals("a phone tool refused as paused: $observed", paused, observed.text())
            assertTrue(observed.isError())
            assertEquals("nothing asked of the slot", 0, slot.runs.size)
            awaitShown(port, paused = true)
        }

        /** The computer's `task_run` on [port] asks the slot for its task. */
        fun assertRunGoesOn(
            port: Int,
            token: String = TOKEN,
        ) {
            awaitShown(port, paused = false)
            val answered = toolCall(port, token, TaskTools.RUN, """{"prompt":"open settings"}""")
            assertFalse("not refused as paused: $answered", answered.text() == paused)
            assertEquals("asked of the slot", 1, slot.runs.size)
        }
    }

    /** A process listening on [port] for [TOKEN], its settings and pairing saved first. */
    private fun listening(record: PauseRecord = PauseRecord(context.noBackupFilesDir)): Process =
        Process(record).apply {
            store.save(ToolServerSettings(enabled = true, port = port))
            store.pair(digestOf(TOKEN))
            start()
            awaitListening(port)
        }

    /** A process made anew over the same files, listening on [port] as they say. */
    private fun again(
        port: Int = this.port,
        record: PauseRecord = PauseRecord(context.noBackupFilesDir),
    ): Process =
        Process(record).apply {
            start()
            awaitListening(port)
        }

    private fun saved(): RecordedPause = PauseRecord(context.noBackupFilesDir).read()

    private fun awaitSaved(paused: Boolean) {
        awaitUntil("saved ${if (paused) "paused" else "allowed"}: ${saved()}") {
            saved() == RecordedPause.Recorded(paused)
        }
    }

    @Test
    fun aPauseOutlivesTheProcess() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.gone()
        again().assertRefusedAsPaused(port)
    }

    @Test
    fun allowedAgainTheNextProcessIsNotPaused() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.hub.allow()
        awaitSaved(false)
        first.gone()
        again().assertRunGoesOn(port)
    }

    @Test
    fun allowedInTheNextProcessTheOneAfterIsNotPaused() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.gone()
        val second = again()
        second.assertRefusedAsPaused(port)
        second.hub.allow()
        awaitSaved(false)
        second.gone()
        again().assertRunGoesOn(port)
    }

    @Test
    fun aStopOfTheComputerFromTheChatOutlivesTheProcess() {
        val first = listening()
        // The chat's stop of the computer's task goes through the slot, not the hub.
        runBlocking { checkNotNull(first.slot.served).pause() }
        awaitSaved(true)
        first.gone()
        again().assertRefusedAsPaused(port)
    }

    @Test
    fun aCommandOnThePhoneTakingOverOutlivesTheProcess() {
        val first = listening()
        runBlocking { checkNotNull(first.slot.served).takeOver() }
        awaitSaved(true)
        first.gone()
        again().assertRefusedAsPaused(port)
    }

    @Test
    fun aPauseOutlivesAChangeOfPortAndThenTheProcess() {
        val first = listening()
        first.pause()
        val other = freePort()
        first.store.save(ToolServerSettings(enabled = true, port = other))
        first.awaitListening(other)
        awaitSaved(true)
        first.gone()
        again(other).assertRefusedAsPaused(other)
    }

    @Test
    fun aPauseAskedForWhileThePortIsTakenOutlivesTheProcess() {
        val first = listening()
        first.portTaken = true
        val taken = freePort()
        first.store.save(ToolServerSettings(enabled = true, port = taken))
        awaitUntil("port taken") { first.hub.state.value == ServerState.PortTaken(taken) }
        first.pause()
        awaitSaved(true)
        first.gone()
        again(taken).assertRefusedAsPaused(taken)
    }

    @Test
    fun allowedAgainWhileTheServerClosesTheNextProcessIsNotPaused() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.holdClosing = true
        val other = freePort()
        first.store.save(ToolServerSettings(enabled = true, port = other))
        awaitUntil("closing") { first.closingHeld.count == 0L }
        first.hub.allow()
        awaitSaved(false)
        first.gone()
        again(other).assertRunGoesOn(other)
    }

    @Test
    fun allowedFromTheComputerPageOnceTheServiceIsGoneTheNextProcessIsNotPaused() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.store.save(ToolServerSettings(enabled = false, port = port))
        awaitUntil("off") { first.hub.state.value == ServerState.Off }
        // The service went with the setting off: nothing serves the hub any more.
        first.gone()
        assertFalse(first.hub.serving)
        first.hub.allow()
        assertEquals("allowed at once", false, first.hub.kept.paused.value)
        awaitSaved(false)
        first.store.save(ToolServerSettings(enabled = true, port = port))
        again().assertRunGoesOn(port)
    }

    @Test
    fun aPauseAllowedAndPausedAgainQuicklyIsSavedPaused() {
        val held = HeldRecord()
        val first = listening(held)
        runBlocking { first.hub.pause() }
        held.awaitWriting()
        // Both come while the pause's write is under way.
        first.hub.allow()
        runBlocking { first.hub.pause() }
        held.release()
        awaitSaved(true)
        // One more change, to know every save asked for before it is done.
        first.hub.allow()
        awaitSaved(false)
        // Listed right after the file is replaced.
        awaitUntil("the last write listed") { held.writes.lastOrNull() == false }
        assertEquals("no write of a state gone by", listOf(true, false), held.writes)
        first.gone()
        again().assertRunGoesOn(port)
    }

    @Test
    fun aPauseHoldsInMemoryBeforeItIsSaved() {
        val held = HeldRecord()
        val first = listening(held)
        runBlocking { first.hub.pause() }
        held.awaitWriting()
        assertEquals("not saved yet", RecordedPause.Recorded(false), saved())
        first.assertRefusedAsPaused(port)
        held.release()
        awaitSaved(true)
    }

    @Test
    fun nothingIsServedBeforeTheRecordIsRead() {
        PauseRecord(context.noBackupFilesDir).write(true)
        val held = HeldReadRecord()
        val first = Process(held)
        first.store.save(ToolServerSettings(enabled = true, port = port))
        first.store.pair(digestOf(TOKEN))
        first.start()
        try {
            awaitUntil("reading") { held.reading.count == 0L }
            assertFalse("listening unread", waitUntil(UNREAD_NS) { first.hub.state.value is ServerState.Listening })
            assertNull("nothing answers", status(TOKEN, port))
            assertNull("nor are its tasks served", first.slot.served)
        } finally {
            held.read.countDown()
        }
        first.awaitListening(port)
        first.assertRefusedAsPaused(port)
    }

    @Test
    fun aPauseThatCannotBeSavedHoldsInMemoryAndIsTold() {
        val failing = FailingRecord()
        val first = listening(failing)
        assertFalse(first.hub.kept.unsaved.value)
        first.pause()
        awaitUntil("told unsaved") { first.hub.kept.unsaved.value }
        first.assertRefusedAsPaused(port)
        assertEquals("nothing saved", RecordedPause.Recorded(false), saved())
        failing.failing = false
        // Tried again after a wait, and at the next start.
        val other = freePort()
        first.store.save(ToolServerSettings(enabled = true, port = other))
        first.awaitListening(other)
        awaitSaved(true)
        awaitUntil("told saved") { !first.hub.kept.unsaved.value }
        first.gone()
        again(other).assertRefusedAsPaused(other)
    }

    @Test
    fun anAllowThatCannotBeSavedHoldsInMemoryAndTheNextProcessIsPausedAgain() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.gone()
        // A directory in the record's place: read as paused, and no write goes through.
        assertTrue(pauseFile.delete() && pauseFile.mkdirs())
        val second = again()
        second.assertRefusedAsPaused(port)
        second.hub.allow()
        awaitUntil("told unsaved") { second.hub.kept.unsaved.value }
        assertEquals("allowed in memory all the same", false, second.hub.kept.paused.value)
        second.assertRunGoesOn(port)
        second.gone()
        again().assertRefusedAsPaused(port)
    }

    @Test
    fun aBrokenRecordBeginsPausedAndAnAllowWritesItAnew() {
        pauseFile.parentFile?.mkdirs()
        pauseFile.writeText("""{"version":1,"paused":""")
        val first = listening()
        first.assertRefusedAsPaused(port)
        first.hub.allow()
        awaitSaved(false)
        first.gone()
        again().assertRunGoesOn(port)
    }

    @Test
    fun aRecordOfAnotherVersionBeginsPaused() {
        pauseFile.parentFile?.mkdirs()
        pauseFile.writeText("""{"version":2,"paused":false}""")
        listening().assertRefusedAsPaused(port)
    }

    @Test
    fun anAllowBeforeTheRecordIsReadIsNotUndoneByIt() {
        val first = listening()
        first.pause()
        awaitSaved(true)
        first.gone()
        val second = Process()
        second.hub.allow()
        second.start()
        second.awaitListening(port)
        second.assertRunGoesOn(port)
        awaitSaved(false)
    }

    /** Pauses the computer in a process, and returns once that is saved. */
    private fun pausedProcess(): Process =
        listening().apply {
            pause()
            awaitSaved(true)
        }

    @Test
    fun aNewPairingDoesNotLetThePauseGo() {
        val first = pausedProcess()
        first.store.pair(digestOf(OTHER))
        first.awaitListening(port)
        first.gone()
        again().assertRefusedAsPaused(port, OTHER)
    }

    @Test
    fun aTokenMadeOnThePhoneDoesNotLetThePauseGo() {
        val first = pausedProcess()
        val token = first.store.newToken()
        first.gone()
        again().assertRefusedAsPaused(port, token)
    }

    @Test
    fun unpairedAndPairedAgainThePauseStays() {
        val first = pausedProcess()
        first.store.unpair()
        awaitUntil("unpaired") { first.hub.state.value == ServerState.Unpaired }
        first.gone()
        val second = Process()
        second.store.pair(digestOf(TOKEN))
        second.start()
        second.awaitListening(port)
        second.assertRefusedAsPaused(port)
    }

    @Test
    fun theSettingTurnedOffAndOnAcrossTheProcessDoesNotLetThePauseGo() {
        val first = pausedProcess()
        first.store.save(ToolServerSettings(enabled = false, port = port))
        awaitUntil("off") { first.hub.state.value == ServerState.Off }
        first.gone()
        val second = Process()
        second.store.save(ToolServerSettings(enabled = true, port = port))
        second.start()
        second.awaitListening(port)
        second.assertRefusedAsPaused(port)
    }

    @Test
    fun settingsResetDoNotLetThePauseGo() {
        val first = pausedProcess()
        first.gone()
        // Settings that cannot be read, reset on the computer page.
        File(context.filesDir, "toolserver/settings.json").writeText("not json")
        val second = Process()
        second.start()
        awaitUntil("settings broken") { second.hub.state.value == ServerState.SettingsBroken }
        second.store.save(ToolServerSettings())
        second.store.save(ToolServerSettings(enabled = true, port = port))
        second.awaitListening(port)
        second.assertRefusedAsPaused(port)
    }

    /** Fails each write while [failing]. */
    private inner class FailingRecord : PauseRecord(context.noBackupFilesDir) {
        @Volatile
        var failing = true

        override fun write(paused: Boolean) {
            if (failing) throw IOException("test: cannot write")
            super.write(paused)
        }
    }

    /** Holds its reads until [read] is counted down. */
    private inner class HeldReadRecord : PauseRecord(context.noBackupFilesDir) {
        val reading = CountDownLatch(1)
        val read = CountDownLatch(1)

        override fun read(): RecordedPause {
            reading.countDown()
            read.await()
            return super.read()
        }
    }

    /** Holds its first write until [release]; [writes] lists what each write saved. */
    private inner class HeldRecord : PauseRecord(context.noBackupFilesDir) {
        val writes: MutableList<Boolean> = CopyOnWriteArrayList()
        private val writing = CountDownLatch(1)
        private val released = CountDownLatch(1)

        override fun write(paused: Boolean) {
            if (writes.isEmpty()) {
                writing.countDown()
                released.await()
            }
            super.write(paused)
            writes += paused
        }

        fun awaitWriting() {
            awaitUntil("writing") { writing.count == 0L }
        }

        fun release() {
            released.countDown()
        }
    }
}

/** How long a server that does not wait for its record gets to listen. */
private const val UNREAD_NS = 1_000_000_000L
