package dev.phoneagent.eval.harness

import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What a batch changes, kept per device until its teardown put it back. */
class BatchJournalTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `what is kept is read back, unset values too, until it is dropped`() {
        val journal = BatchJournal(dir, SERIAL)
        assertNull(journal.left()?.settings)
        journal.keep(SETTINGS)
        assertEquals(SETTINGS, journal.left()?.settings)
        journal.keep(SETTINGS + (FONT to "1.3"))
        assertEquals(SETTINGS + (FONT to "1.3"), BatchJournal(dir, SERIAL).left()?.settings)
        assertEquals(listOf("pending-teardown-emulator-5554.json"), dir.listDirectoryEntries().map { it.name })
        journal.drop()
        assertNull(journal.left()?.settings)
        journal.drop()
    }

    @Test
    fun `journals are kept in the user's state directory, apart from any checkout`() {
        val home = Path.of("/home/u")
        val cells =
            mapOf(
                mapOf("XDG_STATE_HOME" to "/state") to "/state/phoneagent-eval",
                emptyMap<String, String>() to "/home/u/.local/state/phoneagent-eval",
                mapOf("XDG_STATE_HOME" to "") to "/home/u/.local/state/phoneagent-eval",
                mapOf("XDG_STATE_HOME" to "state") to "/home/u/.local/state/phoneagent-eval",
            )
        assertEquals(cells, cells.mapValues { (env, _) -> journalDir(env, home).toString() })
    }

    @Test
    fun `each device has its own, named by a serial a file name can hold`() {
        BatchJournal(dir, "10.0.0.2:5555").keep(SETTINGS)
        assertNull(BatchJournal(dir, SERIAL).left()?.settings)
        assertTrue(dir.resolve("pending-teardown-10.0.0.2_5555.json").exists())
        assertTrue("\"serial\":\"10.0.0.2:5555\"" in dir.resolve("pending-teardown-10.0.0.2_5555.json").readText())
        assertEquals(SETTINGS, BatchJournal(dir, "10.0.0.2:5555").left()?.settings)
        val renamed = dir.resolve("pending-teardown-10.0.0.2_5555.json")
        Files.copy(renamed, dir.resolve("pending-teardown-10.0.0.2.5555.json"))
        val other = assertThrows<HarnessException> { BatchJournal(dir, "10.0.0.2.5555").left() }
        assertTrue("is not what a batch on 10.0.0.2.5555 keeps" in other.message.orEmpty(), other.message)
    }

    @Test
    fun `a file that is not what the harness keeps, or cannot be read, stops the batch`() {
        val file = dir.resolve("pending-teardown-$SERIAL.json")
        val broken =
            listOf(
                "{ not json",
                """{"format":3,"serial":"$SERIAL","settings":[],"mappings":[]}""",
                """{"format":1,"serial":"$SERIAL","settings":[]}""",
                """{"format":2,"serial":"$SERIAL","settings":[{"ns":"other","key":"k","value":null}],"mappings":[]}""",
                """{"format":2,"serial":"$SERIAL","settings":[],"mappings":[{"direction":"UP","port":1}]}""",
                """{"format":2,"serial":"$SERIAL"}""",
            )
        for (text in broken) {
            file.writeText(text)
            val failure = assertThrows<HarnessException>(text) { BatchJournal(dir, SERIAL).left() }
            assertTrue("is not what a batch on $SERIAL keeps" in failure.message.orEmpty(), failure.message)
        }
        Files.delete(file)
        Files.createDirectory(file)
        val unreadable = assertThrows<HarnessException> { BatchJournal(dir, SERIAL).left() }
        assertTrue(unreadable.message.orEmpty().startsWith("cannot read $file"), unreadable.message)
        Files.createFile(file.resolve("inside"))
        val undeleted = assertThrows<HarnessException> { BatchJournal(dir, SERIAL).drop() }
        assertTrue(undeleted.message.orEmpty().startsWith("cannot delete $file"), undeleted.message)
    }

    @Test
    fun `a journal that cannot be kept stops the batch before any change`() {
        val notADir = dir.resolve("runs")
        notADir.writeText("")
        val failure = assertThrows<HarnessException> { BatchJournal(notADir, SERIAL).keep(SETTINGS) }
        assertTrue(failure.message.orEmpty().startsWith("cannot keep what the batch changes in "), failure.message)
    }

    private companion object {
        const val SERIAL = "emulator-5554"
        val FONT = SettingKey(Namespace.SYSTEM, "font_scale")
        val SETTINGS: Map<SettingKey, String?> =
            mapOf(
                SettingKey(Namespace.GLOBAL, "window_animation_scale") to "1.0",
                SettingKey(Namespace.SECURE, "enabled_accessibility_services") to null,
                FONT to "",
            )
    }
}
