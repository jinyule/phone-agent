package dev.phoneagent.eval.device

import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

@Timeout(30)
class ShellQuoteTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a word is single-quoted, and a quote inside it closes, escapes and reopens`() {
        assertEquals("'a b'", shQuote("a b"))
        assertEquals("''", shQuote(""))
        assertEquals("'it'\\''s'", shQuote("it's"))
        assertEquals("''\\'''", shQuote("'"))
        assertEquals("'\$(id);`id`'", shQuote("\$(id);`id`"))
        assertThrows<IllegalArgumentException> { shQuote("a${Char(0)}b") }
    }

    @Test
    fun `a POSIX sh reads every hostile word back as it was`() {
        assertEquals(HOSTILE, wordsSeenBySh(HOSTILE.map(::shQuote)))
    }

    @Test
    fun `a device command's words reach the sh as they were, in order`() {
        for (value in HOSTILE) {
            val command = SettingsPut(SettingKey(Namespace.SYSTEM, "font_scale"), value)
            assertEquals("shell", command.args.first())
            assertEquals(listOf("settings", "put", "system", "font_scale", value), wordsSeenBySh(command.args.drop(1)))
        }
    }

    /** What `sh -c` sees when adb joins [quoted] with spaces into its command line (design §4.3). */
    private fun wordsSeenBySh(quoted: List<String>): List<String> {
        val sh = File("/bin/sh")
        assumeTrue(sh.canExecute(), "no /bin/sh to check the quoting with")
        val line = "printf '%s\\0' " + quoted.joinToString(" ")
        val process =
            ProcessBuilder(sh.path, "-c", line)
                .directory(dir)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        process.outputStream.close()
        val printed = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        check(process.waitFor(10, TimeUnit.SECONDS)) { "sh did not end" }
        assertEquals(0, process.exitValue(), line)
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList(), "the line ran something")
        return printed.split(Char(0)).dropLast(1)
    }
}

/** Words that break a shell line unless quoted: space, Chinese, quotes, `;`, `$()`, a newline, globs. */
private val HOSTILE =
    listOf(
        "a b",
        "测试-小明 你好",
        "it's",
        "'",
        "''",
        "a'b'c",
        "\"double\"",
        "a;b",
        "a && b || c",
        "\$(echo injected)",
        "`echo injected`",
        "\$HOME",
        "line1\nline2",
        "back\\slash\\",
        "*",
        "?",
        "[a]",
        "~",
        "#not a comment",
        "-n",
        "",
        "> out.txt",
        "| cat",
        "!",
        "\t tab",
    )
