package dev.phoneagent.app.server

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.McpAudit
import dev.phoneagent.core.storage.FileStoragePort
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

/**
 * The user's pause of the computer as it is saved and read, with no server: its saves done in place
 * ([inPlace]), or on virtual time ([clock]) where a failed one is tried again.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The scheduler's runCurrent and advanceTimeBy.
@RunWith(AndroidJUnit4::class)
class KeptPauseTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val inPlace = Executor(Runnable::run).asCoroutineDispatcher()
    private val clock = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + inPlace)
    private val audit by lazy { McpAudit(FileStoragePort(folder.root.toPath(), inPlace)) }
    private val record by lazy { Recording(folder.root) }

    @After
    fun cancel() {
        scope.cancel()
    }

    /** The record in [dir]: its writes [fail] while set, and are listed with their time when tried. */
    private inner class Recording(
        dir: File,
    ) : PauseRecord(dir) {
        var fail: (() -> Nothing)? = null
        val tried = mutableListOf<Long>()
        val written = mutableListOf<Boolean>()

        /** Runs as the record is read, once. */
        var whileReading: (() -> Unit)? = null
        var reads = 0

        override fun read(): RecordedPause {
            reads++
            whileReading?.also { whileReading = null }?.invoke()
            return super.read()
        }

        override fun write(paused: Boolean) {
            tried += clock.currentTime
            fail?.invoke()
            super.write(paused)
            written += paused
        }
    }

    private val full: () -> Nothing = { throw IOException("test: no space left") }

    private val launchesNothing =
        object : ClientLauncher {
            override suspend fun launch(model: ChatModel): ClientLaunch? = null

            override fun withdraw(launch: ClientLaunch): Unit = error("nothing is launched")
        }

    /** The pause kept in [record] on virtual time. */
    private fun kept(): KeptPause = KeptPause(record, StandardTestDispatcher(clock))

    /** The process's next start of the server. */
    private fun KeptPause.start(): ServerTasks =
        latest.next { paused -> ClientTasks(launchesNothing, scope, audit, pausedAtStart = paused) }

    /** Reads the record and starts the server, as the process does. */
    private fun KeptPause.started(): KeptPause {
        reload()
        start()
        clock.runCurrent()
        return this
    }

    private fun KeptPause.reload() {
        scope.launch { load() }
        clock.runCurrent()
    }

    private fun KeptPause.pause() {
        runBlocking { latest.pause() }
        clock.runCurrent()
    }

    private fun KeptPause.allow() {
        latest.allow()
        clock.runCurrent()
    }

    private fun after(ms: Long) {
        clock.advanceTimeBy(ms)
        clock.runCurrent()
    }

    /** What the next process reads. */
    private fun onDisk(): RecordedPause = PauseRecord(folder.root).read()

    @Test
    fun aPauseAndAnAllowAreSavedAsTheyComeEachOnce() {
        val kept = KeptPause(record, inPlace)
        runBlocking { kept.load() }
        kept.start()
        assertEquals("nothing to save", emptyList<Boolean>(), record.written)
        runBlocking { kept.latest.pause() }
        assertEquals(listOf(true), record.written)
        kept.latest.allow()
        assertEquals(listOf(true, false), record.written)
        assertFalse(kept.unsaved.value)
    }

    @Test
    fun aPauseThatCouldNotBeSavedIsSavedOnceTheStorageIsWellWithNoOtherChange() {
        val kept = kept().started()
        record.fail = full
        kept.pause()
        assertTrue("told", kept.unsaved.value)
        assertEquals("held in memory", true, kept.paused.value)
        assertEquals(RecordedPause.Recorded(false), onDisk())
        record.fail = null
        after(1_000)
        assertEquals("the next process", RecordedPause.Recorded(true), onDisk())
        assertFalse("told no more", kept.unsaved.value)
        val tries = record.tried.size
        after(3_600_000)
        assertEquals("tried no more", tries, record.tried.size)
    }

    @Test
    fun aSaveThatGoesOnFailingIsTriedAgainAfterLongerWaitsOneAtATime() {
        val kept = kept().started()
        record.fail = full
        // Each is a change, saved at once: none adds a wait of its own.
        kept.pause()
        kept.allow()
        kept.pause()
        record.tried.clear()
        after(100_000)
        assertEquals(listOf<Long>(1_000, 6_000, 36_000, 66_000, 96_000), record.tried)
        assertTrue(kept.unsaved.value)
        assertEquals("never let go for it", true, kept.paused.value)
    }

    @Test
    fun aTryWritesThePauseAsItStandsThen() {
        val kept = kept().started()
        record.fail = full
        kept.pause()
        after(500)
        kept.allow()
        record.fail = null
        after(500)
        assertEquals(listOf(false), record.written)
        assertFalse(kept.unsaved.value)
    }

    @Test
    fun theNextChangeIsSavedAtOnceAndALaterFailureWaitsTheShortestAgain() {
        val kept = kept().started()
        record.fail = full
        kept.pause()
        after(6_000)
        record.fail = null
        kept.allow()
        assertEquals("saved with no wait", listOf(false), record.written)
        assertFalse(kept.unsaved.value)
        record.fail = full
        kept.pause()
        record.fail = null
        after(1_000)
        assertEquals(RecordedPause.Recorded(true), onDisk())
    }

    @Test
    fun aLoadAskedForAgainTriesAtOnce() {
        val kept = kept().started()
        record.fail = full
        kept.pause()
        record.fail = null
        kept.reload()
        assertEquals("read once", 1, record.reads)
        assertEquals(RecordedPause.Recorded(true), onDisk())
        assertFalse(kept.unsaved.value)
    }

    @Test
    fun aWriteThatThrowsAnythingElseIsToldAndTriedAgainToo() {
        val kept = kept().started()
        record.fail = { error("test: not an IOException") }
        kept.pause()
        assertTrue("told", kept.unsaved.value)
        after(1_000)
        record.fail = null
        after(5_000)
        assertEquals(RecordedPause.Recorded(true), onDisk())
        assertFalse(kept.unsaved.value)
    }

    @Test
    fun anAllowThatCouldNotBeSavedIsToldNoMoreOnceTheRecordIsReadToSayIt() {
        val kept = kept()
        record.fail = full
        kept.allow()
        assertTrue(kept.unsaved.value)
        kept.reload()
        assertFalse("the record says not paused", kept.unsaved.value)
        val tries = record.tried.size
        after(100_000)
        assertEquals("nothing left to save", tries, record.tried.size)
    }

    @Test
    fun aRecordThatCannotBeReadIsWrittenAnewPausedAsItIsLoaded() {
        File(folder.root, "toolserver").mkdirs()
        File(folder.root, "toolserver/pause.json").writeText("""{"version":2,"paused":false}""")
        val kept = kept()
        kept.reload()
        assertEquals(true, kept.paused.value)
        assertEquals("before any start or change", RecordedPause.Recorded(true), onDisk())
    }

    @Test
    fun aLoadCancelledWhileItReadsIsDoneAgainByTheNext() {
        PauseRecord(folder.root).write(true)
        val kept = kept()
        var page: Job? = null
        // The computer page's load, its view model cleared while the record is read.
        record.whileReading = { checkNotNull(page).cancel() }
        page = CoroutineScope(otherLane()).launch { kept.load() }
        clock.runCurrent()
        assertTrue(page.isCancelled)
        assertNull("what it read is not taken", kept.paused.value)
        // The server's load, before its first start.
        CoroutineScope(otherLane()).launch { kept.load() }
        clock.runCurrent()
        assertEquals("read again", 2, record.reads)
        assertTrue("the first start is paused", kept.start().paused)
    }

    /** Another dispatcher on the same time than the one the record is read on: a caller of its own. */
    private fun otherLane(): CoroutineDispatcher = StandardTestDispatcher(clock)
}
