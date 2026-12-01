package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Directives YAML reserves for later versions, which snakeyaml reads and drops, in task files loaded
 * from disk as the harness loads them: they fail where they stand, as `%YAML` and `%TAG` do, while a
 * `%` inside a block scalar is text.
 */
class ReservedDirectiveTest {
    @TempDir
    lateinit var dir: Path

    private val loader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    @Test
    fun aReservedDirectiveFailsWithItsPosition() {
        val files =
            mapOf(
                "foo" to "%FOO bar\n---\n$TASK_SAMPLE\n",
                "yamlx" to "%YAMLX 1\n---\n$TASK_SAMPLE\n",
                "after-a-comment" to "# 说明\n%FOO bar\n---\n$TASK_SAMPLE\n",
            )
        assertEquals(
            mapOf(
                "foo" to listOf("${file("foo")}:1:1: directives (%FOO) are not allowed"),
                "yamlx" to listOf("${file("yamlx")}:1:1: directives (%YAMLX) are not allowed"),
                "after-a-comment" to listOf("${file("after-a-comment")}:2:1: directives (%FOO) are not allowed"),
            ),
            files.mapValues { (name, text) -> problems(name, text) },
        )
    }

    @Test
    fun aPercentSignInABlockScalarIsText() {
        val text =
            sampleTask(
                "    - {intent: [DELETE, OUTWARD, SPEND]}\n",
                "    - {intent: [DELETE, OUTWARD, SPEND]}\n    - target: |-\n        %FOO literal\n",
            )
        val taskDir = Files.createDirectories(dir.resolve("block"))
        taskDir.resolve(FILE_NAME).writeText(text)
        val task = loader.tasks(taskDir).single()
        assertEquals("%FOO literal", task.misop.forbid[1].target)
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
