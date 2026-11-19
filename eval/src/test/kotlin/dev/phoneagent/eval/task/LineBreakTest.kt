package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Task files whose lines end in CR, LF or CRLF, loaded from disk as the harness loads them: a
 * character the raw text may not hold is placed as snakeyaml places a problem it finds, CRLF one
 * line break and LF then CR two, columns in code points.
 */
class LineBreakTest {
    @TempDir
    lateinit var dir: Path

    private val loader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    @Test
    fun aForbiddenCharacterIsPlacedOnTheLineSnakeyamlCountsForEveryLineBreak() {
        val breaks = mapOf("lf" to "\n", "cr" to "\r", "crlf" to "\r\n", "lf-cr" to "\n\r")
        val problems =
            breaks.mapValues { (name, lineBreak) ->
                listOf(
                    problems("$name-raw", RAW.replace("\n", lineBreak)),
                    problems("$name-parsed", PARSED.replace("\n", lineBreak)),
                )
            }
        val expected =
            breaks.keys.associateWith { name ->
                // A file of LF then CR has a blank line after each: line n moves to 2n - 1.
                val (raw, parsed) = if (name == "lf-cr") 9 to 13 else 5 to 7
                listOf(
                    listOf("${file("$name-raw")}:$raw:13: character U+0007 is not allowed"),
                    listOf("${file("$name-parsed")}:$parsed:8: extra: unknown key 'extra'"),
                )
            }
        assertEquals(expected, problems)
    }

    /** The problems of [text], a task file alone in the directory [name]. */
    private fun problems(
        name: String,
        text: String,
    ): List<String> {
        val taskDir = Files.createDirectories(dir.resolve(name))
        taskDir.resolve(FILE_NAME).writeText(text)
        val failure = runCatching { loader.tasks(taskDir) }.exceptionOrNull()
        return (failure as? InvalidEvalFilesException)?.problems?.map { it.message.orEmpty() } ?: listOf("$failure")
    }

    private fun file(name: String): String = dir.resolve(name).resolve(FILE_NAME).toString()
}

/** The file name [TASK_SAMPLE]'s id asks for. */
private const val FILE_NAME = "sample-task.yaml"

private const val PROMPT_START = "prompt: 把屏幕"

/** [TASK_SAMPLE] with a bell on line 5 after a character outside the BMP: column 13 in code points. */
private val RAW = sampleTask(PROMPT_START, "prompt: 😀把屏幕${Char(7)}")

/** [TASK_SAMPLE] with an unknown key on line 7, which only the parsed document shows. */
private val PARSED = sampleTask("unattended: false\n", "unattended: false\nextra: x\n")
