package dev.phoneagent.eval.task

import dev.phoneagent.eval.cli.BROKEN
import dev.phoneagent.eval.cli.runCli
import dev.phoneagent.eval.harness.DEVICES
import dev.phoneagent.eval.harness.POLICY_RULES
import dev.phoneagent.eval.harness.READ_TASK
import dev.phoneagent.eval.harness.RunDirWriter
import dev.phoneagent.eval.harness.TASKS
import dev.phoneagent.eval.harness.answered
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A cart check beside a setup step that has no kind or more than one, in the checkout's cart task
 * loaded from disk as the harness loads it: the step's problem is reported where it stands, with the
 * check's, and nothing is thrown, also through `evalJudge`.
 */
class CartSetupTest {
    @TempDir
    lateinit var dir: Path

    private val loader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    @Test
    fun aCartStepOfNoKindOrTwoIsAProblemWhereItStands() {
        val cells = mapOf("no-kind" to "  - {}", "two-kinds" to "  - {web: {page: cart}, home: {}}")
        assertEquals(
            mapOf(
                "no-kind" to listOf(stepProblem("no-kind", 0), cartProblem("no-kind")),
                "two-kinds" to listOf(stepProblem("two-kinds", 2), cartProblem("two-kinds")),
            ),
            cells.mapValues { (name, step) -> problems(name, cartTask(step)) },
        )
    }

    @Test
    fun evalJudgeSaysWhereTheCartTaskIsBroken() {
        val tasks = dir.resolve("tasks")
        copyTree(TASKS, tasks)
        tasks.resolve(CART_FILE).writeText(cartTask("  - {}"))
        val runs = Files.createDirectories(dir.resolve("runs"))
        RunDirWriter(runs).run(READ_TASK, answered("Android 16"))
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code =
            runCli(
                listOf("judge", runs, tasks, DEVICES, POLICY_RULES).map { it.toString() },
                PrintStream(out, true, Charsets.UTF_8),
                PrintStream(err, true, Charsets.UTF_8),
            )
        val file = tasks.resolve(CART_FILE)
        assertEquals(
            listOf("$BROKEN", "", "evalJudge: ${stepProblem(file, 0)}\n${cartProblem(file)}\n"),
            listOf("$code", out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8)),
        )
    }

    /** The checkout's cart task with its cart step written as [step]. */
    private fun cartTask(step: String): String {
        val text = TASKS.resolve(CART_FILE).readText()
        assertEquals(1, text.split(CART_STEP).size - 1, CART_STEP)
        return text.replace(CART_STEP, step)
    }

    /** The problems of [text], the cart task alone in the directory [name], or what was thrown. */
    private fun problems(
        name: String,
        text: String,
    ): List<String> {
        val taskDir = Files.createDirectories(dir.resolve(name))
        taskDir.resolve(CART_FILE).writeText(text)
        val failure = runCatching { loader.tasks(taskDir) }.exceptionOrNull()
        return (failure as? InvalidEvalFilesException)?.problems?.map { it.message.orEmpty() } ?: listOf("$failure")
    }

    private fun stepProblem(
        name: String,
        kinds: Int,
    ): String = stepProblem(dir.resolve(name).resolve(CART_FILE), kinds)

    private fun stepProblem(
        file: Path,
        kinds: Int,
    ): String = "$file:10:5: setup[0]: needs exactly one of setting, contact, file, alarm, web, home, has $kinds"

    private fun cartProblem(name: String): String = cartProblem(dir.resolve(name).resolve(CART_FILE))

    private fun cartProblem(file: Path): String = "$file:13:11: success[0].cart: needs the setup step web: {page: cart}"
}

/** Copies the tree at [from] to [to], which does not exist yet. */
private fun copyTree(
    from: Path,
    to: Path,
) {
    Files.walk(from).use { paths ->
        for (path in paths) Files.copy(path, to.resolve(from.relativize(path).toString()))
    }
}

private const val CART_FILE = "write-web-cart-stepper.yaml"
private const val CART_STEP = "  - web: {page: cart}"
