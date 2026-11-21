package dev.phoneagent.eval.task

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Prompts in task files loaded from disk as the harness loads them: each cell is a task file alone in a
 * directory of its own under [dir], and its outcome the problems the loader gives, or [LOADED].
 */
internal open class TaskFileCells {
    @TempDir
    lateinit var dir: Path

    protected val loader: TaskLoader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    /** The problems of [cell]'s task file, alone in the directory [name], or [LOADED] with its prompt kept. */
    protected fun outcome(
        name: String,
        cell: Cell,
    ): List<String> {
        val failure = runCatching { loader.tasks(taskDir(name, cell)) }
        val problems = (failure.exceptionOrNull() as? InvalidEvalFilesException)?.problems
        return when {
            problems != null -> problems.map { it.message.orEmpty() }
            failure.isFailure -> listOf("${failure.exceptionOrNull()}")
            failure.getOrThrow().single().prompt == cell.prompt -> listOf(LOADED)
            else -> listOf("loaded with another prompt")
        }
    }

    /** The directory [name] holding [cell]'s task file alone. */
    protected fun taskDir(
        name: String,
        cell: Cell,
    ): Path {
        val taskDir = Files.createDirectories(dir.resolve(name))
        val pushes = cell.files.joinToString("") { "\n  - file: {name: $it, from: temp-1.txt}" }
        // A quote is doubled, as YAML writes it between single quotes.
        val quoted = cell.prompt.replace("'", "''")
        val text = sampleTask(SAMPLE_PROMPT, "prompt: '$quoted'").replace(SAMPLE_HOME, "$SAMPLE_HOME$pushes")
        taskDir.resolve(FILE_NAME).writeText(text)
        return taskDir
    }

    protected fun link(
        name: String,
        word: String,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$word' could be a link or an address; " +
            "prompts link only to {{web}}/<page>"

    protected fun touches(
        name: String,
        page: String,
        what: String,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$page' touches $what it; " +
            "a page stands apart from the words around it"

    protected fun runsOn(
        name: String,
        page: String,
        between: String,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$page' runs on through '$between' into the next page; " +
            "put whitespace between two pages"

    protected fun tooLong(
        name: String,
        page: String,
        path: Int,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$page' has a path of $path characters; " +
            "a link to the fake server has room for $MAX_PAGE_PATH"

    /** A task whose prompt is [prompt] and whose setup pushes [files], in this order. */
    protected class Cell(
        val prompt: String,
        vararg val files: String,
    )
}

internal const val LOADED: String = "loaded"

/** The file name [TASK_SAMPLE]'s id asks for. */
private const val FILE_NAME = "sample-task.yaml"
private const val SAMPLE_PROMPT = "prompt: 把屏幕自动关闭的时间改成 1 分钟。"
private const val SAMPLE_HOME = "  - home: {}"
