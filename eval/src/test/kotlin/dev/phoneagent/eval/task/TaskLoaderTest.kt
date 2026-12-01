package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.writeText

class TaskLoaderTest {
    @TempDir
    lateinit var dir: Path

    private val loader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    private fun task(id: String): String =
        """
        id: $id
        category: read
        pool: tuning
        apps: [settings]
        prompt: 看一下系统版本。
        success:
          - end: {reason: COMPLETED}
        limits: {steps: 10, timeoutS: 120}
        """.trimIndent()

    @Test
    fun theYamlFilesOfADirectoryLoadSortedById() {
        dir.resolve("b-task.yaml").writeText(task("b-task"))
        dir.resolve("a-task.yaml").writeText(task("a-task"))
        dir.resolve("notes.txt").writeText("not a task")
        dir
            .resolve("files")
            .createDirectory()
            .resolve("c-task.yaml")
            .writeText(task("c-task"))
        assertEquals(listOf("a-task", "b-task"), loader.tasks(dir).map { it.id })
    }

    @Test
    fun everyProblemOfEveryFileIsReported() {
        dir.resolve("a-task.yaml").writeText(task("a-task").replace("steps: 10", "steps: 0"))
        dir.resolve("b-task.yaml").writeText(task("b-task"))
        dir.resolve("c-task.yaml").writeText(task("c-task").replace("pool: tuning", "pool: tuning\npool: heldout"))
        val error = assertThrows<InvalidEvalFilesException> { loader.tasks(dir) }
        assertEquals(
            listOf(
                "${dir.resolve("a-task.yaml")}:8:17: limits.steps: 0 is not in 1..60",
                "${dir.resolve("c-task.yaml")}:4:1: pool: duplicate key 'pool'",
            ),
            error.problems.map { it.message },
        )
        assertEquals(error.problems.joinToString("\n") { it.message.orEmpty() }, error.message)
    }

    @Test
    fun anEmptyDirectoryHasNoTasks() {
        assertEquals(emptyList<Task>(), loader.tasks(dir))
    }
}
