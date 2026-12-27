package dev.phoneagent.app.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** The user's pause of the computer on disk, read as paused whenever the file cannot be told. */
class PauseRecordTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val pauseFile get() = File(noBackup, "toolserver/pause.json")

    private fun record() = PauseRecord(noBackup)

    private fun stored(text: String) {
        pauseFile.parentFile?.mkdirs()
        pauseFile.writeText(text)
    }

    @Test
    fun withNoFileTheComputerIsNotPausedAndNothingIsWritten() {
        assertEquals(RecordedPause.Recorded(false), record().read())
        assertFalse(pauseFile.exists())
    }

    @Test
    fun aPauseAndAnAllowAreWrittenAsVersionOneAndReadBack() {
        record().write(true)
        assertEquals("""{"version":1,"paused":true}""", pauseFile.readText())
        assertEquals(RecordedPause.Recorded(true), record().read())
        record().write(false)
        assertEquals("""{"version":1,"paused":false}""", pauseFile.readText())
        assertEquals(RecordedPause.Recorded(false), record().read())
    }

    @Test
    fun aFileOfVersionOneIsReadAsItSays() {
        stored("""{"paused":true,"version":1}""")
        assertEquals(RecordedPause.Recorded(true), record().read())
        stored(""" { "version" : 1, "paused" : false } """)
        assertEquals(RecordedPause.Recorded(false), record().read())
    }

    @Test
    fun aFileThatIsNotJsonIsReadAsPaused() {
        stored("""{"version":1,"paused":fal""")
        assertUnreadable(record().read())
    }

    @Test
    fun aFileThatIsNotAnObjectIsReadAsPaused() {
        stored("false")
        assertUnreadable(record().read())
    }

    @Test
    fun anEmptyFileIsReadAsPaused() {
        stored("")
        assertUnreadable(record().read())
    }

    @Test
    fun aFileWithoutItsPauseIsReadAsPaused() {
        stored("""{"version":1}""")
        assertUnreadable(record().read())
    }

    @Test
    fun aFileWithAPauseOfAnotherTypeIsReadAsPaused() {
        stored("""{"version":1,"paused":"false"}""")
        assertUnreadable(record().read())
        stored("""{"version":1,"paused":0}""")
        assertUnreadable(record().read())
    }

    @Test
    fun aFileWithAFieldMoreIsReadAsPaused() {
        stored("""{"version":1,"paused":false,"until":0}""")
        assertUnreadable(record().read())
    }

    @Test
    fun aFileOfAnotherVersionIsReadAsPaused() {
        stored("""{"version":2,"paused":false}""")
        assertEquals(RecordedPause.Unreadable("version"), record().read())
    }

    @Test
    fun aFileWithoutAVersionOrWithOneThatIsNotANumberIsReadAsPaused() {
        stored("""{"paused":false}""")
        assertEquals(RecordedPause.Unreadable("version"), record().read())
        stored("""{"version":"1","paused":false}""")
        assertEquals(RecordedPause.Unreadable("version"), record().read())
        stored("""{"version":1.5,"paused":false}""")
        assertEquals(RecordedPause.Unreadable("version"), record().read())
    }

    @Test
    fun aVersionSpeltOtherwiseThanItIsWrittenIsReadAsPaused() {
        for (version in listOf("1e0", "1E0", "10e-1", "01", "1.0", "+1", "4294967297", "true", "null")) {
            stored("""{"version":$version,"paused":false}""")
            assertEquals("version $version", RecordedPause.Unreadable("version"), record().read())
        }
    }

    @Test
    fun aPauseSpeltOtherwiseThanItIsWrittenIsReadAsPaused() {
        for (paused in listOf("False", "FALSE", "fAlSe", "TRUE", "null", "no")) {
            stored("""{"version":1,"paused":$paused}""")
            assertEquals("paused $paused", RecordedPause.Unreadable("paused"), record().read())
        }
    }

    @Test
    fun aFileThatSaysAFieldTwiceIsReadAsPausedWhicheverComesLast() {
        for (fields in listOf(
            """"version":1,"paused":true,"paused":false""",
            """"version":1,"paused":false,"paused":true""",
            """"version":1,"paused":false,"paused":false""",
            """"version":2,"version":1,"paused":false""",
        )) {
            stored("{$fields}")
            assertEquals(fields, RecordedPause.Unreadable("repeated"), record().read())
        }
    }

    @Test
    fun aDirectoryInPlaceOfTheFileIsReadAsPausedAndCannotBeWritten() {
        assertTrue(pauseFile.mkdirs())
        assertUnreadable(record().read())
        assertThrows(IOException::class.java) { record().write(false) }
        assertTrue("left as it was", pauseFile.isDirectory)
        assertUnreadable(record().read())
    }

    @Test
    fun aWriteThatFailsLeavesTheFileAsItWas() {
        record().write(true)
        val dir = checkNotNull(pauseFile.parentFile)
        // The temporary file next to it cannot be made.
        assertTrue(File(dir, "pause.json.tmp").mkdir())
        assertThrows(IOException::class.java) { record().write(false) }
        assertEquals(RecordedPause.Recorded(true), record().read())
    }

    @Test
    fun anUnreadableFileNamesWhyByItsClassAlone() {
        stored("not json")
        val read = record().read() as RecordedPause.Unreadable
        assertFalse("no path in ${read.reason}", read.reason.contains(noBackup.path))
        assertTrue("a class name: ${read.reason}", read.reason.startsWith("kotlinx.serialization."))
    }

    private fun assertUnreadable(read: RecordedPause) {
        assertTrue("unreadable: $read", read is RecordedPause.Unreadable)
        assertTrue("read as paused", read.paused)
    }
}
