package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.PREPARED_SETTINGS
import dev.phoneagent.eval.device.PortMapping
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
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
        journal.keep(BASELINE + SETTINGS)
        assertEquals(BASELINE + SETTINGS, BatchJournal(dir, SERIAL).left()?.settings)
        assertEquals(listOf("pending-teardown-emulator-5554.json"), dir.listDirectoryEntries().map { it.name })
        journal.drop()
        assertNull(journal.left()?.settings)
        journal.drop()
    }

    @Test
    fun `a device's lock held in this JVM is refused without opening its file again, and taken once released`() {
        var opened = 0
        val opens = { file: Path ->
            opened++
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        }
        val first = checkNotNull(BatchJournal(dir, SERIAL, opens).lock()) { "the first lock is taken" }
        // A second channel on the file, once closed, releases the first's lock on some systems.
        assertNull(BatchJournal(dir, SERIAL, opens).lock())
        val roundabout = Files.createDirectories(dir.resolve("sub")).resolve("..")
        assertNull(BatchJournal(roundabout, SERIAL, opens).lock(), "the same file by another path")
        assertEquals(1, opened, "channels opened on the lock file")
        first.close()
        val again = checkNotNull(BatchJournal(dir, SERIAL, opens).lock()) { "the lock is taken once released" }
        again.close()
        assertEquals(2, opened, "channels opened on the lock file")
    }

    @Test
    fun `a device's lock whose file could not be opened is taken on the next try`() {
        var tries = 0
        val opens = { file: Path ->
            if (tries++ == 0) throw IOException("the disk is busy")
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        }
        val failed = assertThrows<HarnessException> { BatchJournal(dir, SERIAL, opens).lock() }
        assertTrue("the disk is busy" in failed.message.orEmpty(), failed.message)
        val taken = BatchJournal(dir, SERIAL, opens).lock()
        assertTrue(taken != null, "the lock is taken once its file opens")
        taken?.close()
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
        val formats =
            mapOf(
                """{"format":1,"serial":"$SERIAL","settings":[]}""" to "it is of format 1, not 2",
                """{"format":"2","serial":"$SERIAL","settings":[],"mappings":[]}""" to "it is of format \"2\", not 2",
                """{"serial":"$SERIAL","settings":[],"mappings":[]}""" to "it names no format, not 2",
                """[2]""" to "it names no format, not 2",
            )
        for ((text, reason) in formats) {
            file.writeText(text)
            val failure = assertThrows<HarnessException>(text) { BatchJournal(dir, SERIAL).left() }
            assertTrue(failure.message.orEmpty().endsWith("keeps: $reason"), failure.message)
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
    fun `a journal of the right format and device whose shape is not a batch's is refused`() {
        val journal = BatchJournal(dir, SERIAL)
        val file = dir.resolve("pending-teardown-$SERIAL.json")
        journal.keep(SETTINGS, listOf(FORWARD))
        val good = file.readText()
        val setting = Regex("""\{"ns":"global","key":"window_animation_scale"[^}]*}""").find(good)!!.value
        val edited =
            mapOf(
                "a key twice" to good.replace("\"serial\":", "\"serial\":\"other\",\"serial\":"),
                "a key out of place" to good.replace("{\"format\":2,", "{").replace("}\n", ",\"format\":2}\n"),
                "a key not the journal's" to good.replace("{\"format\":2,", "{\"format\":2,\"note\":1,"),
                "a setting twice" to good.replace(setting, "$setting,$setting"),
            )
        val kept =
            mapOf(
                "no settings" to (emptyMap<SettingKey, String?>() to emptyList()),
                "some of the preparation's" to (SETTINGS - PREPARED_SETTINGS.first() to emptyList()),
                "the preparation's and some of the baseline" to (SETTINGS + (FONT to "1") to emptyList()),
                "a mapping twice" to (SETTINGS to listOf(FORWARD, FORWARD)),
                "two forwards" to (SETTINGS to listOf(FORWARD, PortMapping(PortMapping.Direction.FORWARD, 47_312))),
                "no port" to (SETTINGS to listOf(PortMapping(PortMapping.Direction.REVERSE, 0))),
                "a port too high" to (SETTINGS to listOf(PortMapping(PortMapping.Direction.REVERSE, 65_536))),
            )
        val refused =
            edited.mapValues { (_, text) ->
                file.writeText(text)
                refusal(journal)
            } +
                kept.mapValues { (_, shape) ->
                    journal.keep(shape.first, shape.second)
                    refusal(journal)
                }
        val reasons =
            mapOf(
                "a key twice" to "it is not written as a batch writes it",
                "a key out of place" to "it is not written as a batch writes it",
                "a key not the journal's" to "Encountered an unknown key 'note'",
                "a setting twice" to "a setting is kept twice",
                "no settings" to "its settings are not those of a stage of a batch",
                "some of the preparation's" to "its settings are not those of a stage of a batch",
                "the preparation's and some of the baseline" to "its settings are not those of a stage of a batch",
                "a mapping twice" to "a port mapping is kept twice",
                "two forwards" to "it keeps more than one forward",
                "no port" to "a port mapping is not of a port",
                "a port too high" to "a port mapping is not of a port",
            )
        assertEquals(
            reasons.mapValues { true },
            refused.mapValues { (name, message) ->
                reasons.getValue(name) in
                    message
            },
        )
        journal.keep(BASELINE + SETTINGS, listOf(FORWARD, PortMapping(PortMapping.Direction.REVERSE, 1)))
        assertEquals(listOf(FORWARD, PortMapping(PortMapping.Direction.REVERSE, 1)), journal.left()?.mappings)
    }

    /** Why [journal]'s file is refused, as [BatchJournal.left] says, or `"read"` when it is not. */
    private fun refusal(journal: BatchJournal): String =
        try {
            journal.left()
            "read"
        } catch (refused: HarnessException) {
            // The cell compares the reason.
            refused.message.orEmpty()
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

        /** What a batch keeps before the preparation's first change: an unset value, an empty one, and others. */
        val SETTINGS: Map<SettingKey, String?> =
            PREPARED_SETTINGS.associateWith { "1.0" } +
                mapOf(
                    SettingKey(Namespace.SECURE, "enabled_accessibility_services") to null,
                    SettingKey(Namespace.GLOBAL, "stay_on_while_plugged_in") to "",
                )

        /** The tracked settings' baseline a batch adds before its first run. */
        val BASELINE: Map<SettingKey, String?> = TRACKED_SETTINGS.associateWith { "1.3" }

        val FORWARD = PortMapping(PortMapping.Direction.FORWARD, 47_311)
    }
}
