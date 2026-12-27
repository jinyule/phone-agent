package dev.phoneagent.app.ui.computer

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.server.Confirm
import dev.phoneagent.app.server.Pairing
import dev.phoneagent.app.server.PauseRecord
import dev.phoneagent.app.server.RecordedPause
import dev.phoneagent.app.server.RecordingSlot
import dev.phoneagent.app.server.ServerCounts
import dev.phoneagent.app.server.ServerParts
import dev.phoneagent.app.server.ServerState
import dev.phoneagent.app.server.Serving
import dev.phoneagent.app.server.ShellKeys
import dev.phoneagent.app.server.TOKEN
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerState
import dev.phoneagent.app.server.ToolServerStore
import dev.phoneagent.app.server.awaitUntil
import dev.phoneagent.app.server.digestOf
import dev.phoneagent.app.server.freePort
import dev.phoneagent.app.server.status
import dev.phoneagent.app.server.waitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.CountDownLatch

/** The computer page's state and what its actions save, over a hub on files of the test's own. */
@RunWith(AndroidJUnit4::class)
class ComputerViewModelTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val store by lazy { ToolServerStore(files, noBackup) }
    private val slot = RecordingSlot()
    private val hub by lazy { ToolServerHub(context, store, slot) }
    private var started = 0
    private val model by lazy { ComputerViewModel(hub) { started++ } }
    private var serving: Serving? = null

    @After
    fun stop() {
        serving?.close()
    }

    private fun page() = model.page.value

    /**
     * The page once the main looper has run: each flow the page combines yields after a value, on
     * the main looper, and takes the next one only after that.
     */
    private fun shown(): ComputerPage {
        shadowOf(Looper.getMainLooper()).idle()
        return page()
    }

    private fun settings(): ToolServerSettings? = (store.state.value as? ToolServerState.Loaded)?.settings

    private fun digest(): String? = ((store.state.value as? ToolServerState.Loaded)?.pairing as? Pairing.Paired)?.digest

    /** The page once it has read the files. */
    private fun read(): ComputerPage {
        awaitUntil("the page read the files") { page().stored != null }
        return page()
    }

    private fun awaitSettings(expected: ToolServerSettings) {
        waitUntil { settings() == expected }
        assertEquals(expected, settings())
    }

    private fun awaitProblem(expected: ComputerProblem?) {
        waitUntil { page().problem == expected }
        assertEquals(expected, page().problem)
    }

    /** Puts a file where the server's directories are, so that every write fails. */
    private fun blockWrites() {
        listOf(files, noBackup).forEach { dir ->
            File(dir, "toolserver").deleteRecursively()
            File(dir, "toolserver").writeText("in the way")
        }
    }

    @Test
    fun itShowsTheSettingsAndThePairingAsRead() {
        store.save(ToolServerSettings(port = 29_480, screenshots = false))
        store.pair(digestOf(TOKEN))
        val page = read()
        assertEquals(ToolServerSettings(port = 29_480, screenshots = false), page.stored?.settings)
        assertEquals(digestOf(TOKEN), (page.stored?.pairing as? Pairing.Paired)?.digest)
        assertNull(page.token)
        assertNull(page.problem)
    }

    @Test
    fun turningTheSettingOnSavesItAndStartsTheService() {
        read()
        model.turn(true)
        awaitSettings(ToolServerSettings(enabled = true))
        awaitUntil("the service started") { started == 1 }
    }

    @Test
    fun turningItOffSavesItAndStartsNothing() {
        store.save(ToolServerSettings(enabled = true))
        read()
        model.turn(false)
        awaitSettings(ToolServerSettings(enabled = false))
        assertEquals(0, started)
    }

    @Test
    fun aPortTheServerTakesIsSaved() {
        read()
        for (port in listOf(1024, 65_535, 29_500)) {
            model.choosePort(" $port ")
            awaitSettings(ToolServerSettings(port = port))
        }
        assertNull(page().problem)
    }

    @Test
    fun anythingElseIsAPortProblemAndSavesNothing() {
        read()
        for (text in listOf("", "port", "1023", "65536", "-29500", "29500x", "2147483648")) {
            // A page of its own for each, so the problem an earlier text showed cannot stand for this one's.
            val fresh = ComputerViewModel(hub) { started++ }
            awaitUntil("the page read the files") { fresh.page.value.stored != null }
            assertNull(text, fresh.page.value.problem)
            fresh.choosePort(text)
            waitUntil { fresh.page.value.problem != null }
            assertEquals(text, ComputerProblem.PORT, fresh.page.value.problem)
        }
        // Nothing was started: a port problem is found before any write.
        assertEquals(ToolServerSettings(), settings())
        assertFalse("nothing written", File(files, "toolserver/settings.json").exists())
    }

    @Test
    fun theNextChangeClearsTheProblem() {
        read()
        model.choosePort("port")
        assertEquals(ComputerProblem.PORT, shown().problem)
        model.chooseScreenshots(false)
        awaitSettings(ToolServerSettings(screenshots = false))
        assertNull(page().problem)
    }

    @Test
    fun theConfirmationsAndTheScreenshotsAreSaved() {
        read()
        model.chooseConfirm(Confirm.REFUSE)
        awaitSettings(ToolServerSettings(confirm = Confirm.REFUSE))
        model.chooseScreenshots(false)
        awaitSettings(ToolServerSettings(confirm = Confirm.REFUSE, screenshots = false))
        model.chooseConfirm(Confirm.ON_PHONE)
        awaitSettings(ToolServerSettings(screenshots = false))
    }

    @Test
    fun aNewTokenIsPairedAndShownUntilSeen() {
        read()
        model.newToken()
        awaitUntil("the token shown") { page().token != null }
        val token = requireNotNull(page().token)
        assertEquals(digestOf(token), digest())
        model.tokenSeen()
        assertNull(shown().token)
        assertEquals(digestOf(token), digest())
    }

    @Test
    fun unpairingForgetsTheComputer() {
        store.pair(digestOf(TOKEN))
        read()
        model.unpair()
        awaitUntil("unpaired") { page().stored?.pairing == Pairing.None }
        assertFalse(File(noBackup, "toolserver/token.sha256").exists())
    }

    @Test
    fun resetReplacesSettingsThatCannotBeReadAndKeepsThePairing() {
        store.pair(digestOf(TOKEN))
        File(files, "toolserver/settings.json").apply { parentFile?.mkdirs() }.writeText("{ not json")
        store.load()
        assertNull(read().stored?.settings)
        model.reset()
        awaitSettings(ToolServerSettings())
        assertEquals(digestOf(TOKEN), digest())
    }

    @Test
    fun aWriteThatFailsIsAStorageProblemAndChangesNothing() {
        read()
        val before = store.state.value
        blockWrites()
        model.turn(true)
        awaitProblem(ComputerProblem.STORAGE)
        assertEquals(0, started)
        model.newToken()
        // The problem is cleared as the write starts and shown again once it has failed.
        awaitProblem(ComputerProblem.STORAGE)
        assertNull(page().token)
        assertEquals(before, store.state.value)
    }

    @Test
    fun withNoServiceAPauseLeftByTheProcessBeforeIsShownAndAllowedAgain() {
        val record = PauseRecord(context.noBackupFilesDir)
        record.write(true)
        read()
        awaitUntil("the pause read") { page().paused }
        assertFalse("nothing serves the hub", hub.serving)
        model.allow()
        awaitUntil("allowed") { !page().paused }
        awaitUntil("saved") { record.read() == RecordedPause.Recorded(false) }
        assertFalse(page().pauseUnsaved)
    }

    @Test
    fun untilTheRecordIsReadThePageDoesNotSayTheComputerIsPaused() {
        val read = CountDownLatch(1)
        val held =
            object : PauseRecord(context.noBackupFilesDir) {
                override fun read(): RecordedPause {
                    read.await()
                    return super.read()
                }
            }
        held.write(true)
        val parts =
            object : ServerParts() {
                override fun pauseRecord(context: Context): PauseRecord = held
            }
        val model = ComputerViewModel(ToolServerHub(context, store, slot, parts = parts)) { started++ }
        try {
            awaitUntil("the page read the settings") { model.page.value.stored != null }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("no Allow again for a pause not known yet", model.page.value.paused)
        } finally {
            read.countDown()
        }
        awaitUntil("the pause read") { model.page.value.paused }
    }

    @Test
    fun anAllowThatCannotBeSavedIsShownAndAllowsAllTheSame() {
        // A directory in the record's place: read as paused, and no write goes through.
        assertTrue(File(context.noBackupFilesDir, "toolserver/pause.json").mkdirs())
        read()
        awaitUntil("the pause read") { page().paused }
        model.allow()
        awaitUntil("told unsaved") { page().pauseUnsaved }
        assertFalse("allowed in memory", page().paused)
    }

    @Test
    fun itCountsTheConnectionsTheServerDidNotServe() {
        read()
        hub.events.turnedAway()
        hub.events.dropped()
        hub.events.acceptFailed("java.io.IOException")
        awaitUntil("counted") { page().counts == ServerCounts(turnedAway = 1, dropped = 1, acceptFailed = 1) }
    }

    @Test
    fun withNoServiceItShowsWhatTheShellIsTold() {
        store.save(ToolServerSettings(enabled = true))
        assertEquals(ServerState.Unpaired, read().server)
        assertEquals("unpaired", status(hub).getString(ShellKeys.STATE))
        store.save(ToolServerSettings(enabled = false))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ServerState.Off, page().server)
        assertEquals("off", status(hub).getString(ShellKeys.STATE))
    }

    @Test
    fun itShowsWhatTheServerDoesAndAllowsTheComputerAgain() {
        val port = freePort()
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
        read()
        serving = Serving(hub).also { it.start() }
        awaitUntil("listening shown") { page().server == ServerState.Listening(port, paused = false) }
        runBlocking { requireNotNull(slot.served) { "the computer's tasks are served" }.pause() }
        awaitUntil("paused shown") { page().server == ServerState.Listening(port, paused = true) }
        model.allow()
        awaitUntil("listening shown again") { page().server == ServerState.Listening(port, paused = false) }
        assertNotNull(page().stored)
    }
}
