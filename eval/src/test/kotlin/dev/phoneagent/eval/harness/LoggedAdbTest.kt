package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.ContentWriteStdin
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.mcp.Secret
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/** The harness log of the adb commands a batch ran. */
class LoggedAdbTest {
    @TempDir
    lateinit var runs: Path

    private val time = TestTimeSource()

    private fun writer() = RunWriter.create(runs, "20261123T010203Z-abc123", Redaction(listOf(Secret(SECRET))))

    @Test
    fun `a command is logged by its line, exit code and time, without its stdin or what it printed`() {
        val writer = writer()
        val fake = FakeAdb()
        val release = Getprop("ro.build.version.release")
        fake.answer(line(release), out("16 $SECRET\n", exit = 3, stderr = "said $SECRET"))
        val write = ContentWriteStdin("""{"key":"$SECRET"}""".toByteArray())
        val adb =
            LoggedAdb(
                { command ->
                    time += 7.milliseconds
                    fake.run(command)
                },
                writer,
                time,
            )
        val output = adb.run(release)
        adb.run(write)
        assertEquals(3, output.exitCode)
        assertEquals("16 $SECRET\n", output.text)
        assertEquals(
            "${release.line} -> exit 3 in 7 ms\n${write.line} -> exit 0 in 7 ms\n",
            writer.root.resolve(HARNESS_LOG).readText(),
        )
    }

    @Test
    fun `a command that could not run is logged, redacted, and its failure reaches the caller`() {
        val writer = writer()
        val failure = AdbException("cannot start /x/adb\nfor $SECRET")
        val adb =
            LoggedAdb(
                Adb {
                    time += 12.milliseconds
                    throw failure
                },
                writer,
                time,
            )
        val release = Getprop("ro.build.version.release")
        assertSame(failure, assertThrows<AdbException> { adb.run(release) })
        assertEquals(
            "${release.line} -> not run in 12 ms: cannot start /x/adb for ${Redaction.placeholder(1)}\n",
            writer.root.resolve(HARNESS_LOG).readText(),
        )
    }

    private companion object {
        const val SECRET = "a-secret-of-the-batch"
    }

    @Test
    fun `a line the log cannot take fails no command, and the lines it missed are told once asked`() {
        val writer = writer()
        val fake = FakeAdb()
        val release = Getprop("ro.build.version.release")
        fake.answer(line(release), out("16\n"))
        val adb = LoggedAdb(fake, writer, time)
        assertEquals(null, adb.unlogged)
        adb.run(release)
        val log = writer.root.resolve(HARNESS_LOG)
        Files.delete(log)
        Files.createDirectory(log)
        assertEquals("16\n", assertDoesNotThrow { adb.run(release) }.text)
        assertDoesNotThrow { adb.run(release) }
        val unlogged = adb.unlogged.orEmpty()
        assertTrue(unlogged.startsWith("the harness log missed 2 adb lines, the first as cannot append to"), unlogged)
    }
}
