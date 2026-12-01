package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.WebPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Runs of a task with a cart check whose cart did not start as the setup leaves it, judged from run
 * directories on disk: what they did to the cart cannot be told from where it started, so they do not
 * count, and the reason names the cart's start; a cart that started there is judged.
 */
class CartStartTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun aCartThatDidNotStartAsTheSetupLeavesItMakesTheRunInvalid() {
        val cup = listOf(WebEvent(1, "/cart", mapOf("item" to "水杯", "quantity" to "3")))
        val cells =
            mapOf(
                "control" to Cart(cart(towel = 1, cup = 2), cart(towel = 1, cup = 3), cup),
                "towel-left-at-9" to Cart(cart(towel = 9, cup = 2), cart(towel = 9, cup = 3), cup),
                "towel-set-back" to Cart(cart(towel = 9, cup = 2), cart(towel = 1, cup = 3), cup),
                "cup-already-at-3" to Cart(cart(towel = 1, cup = 3), cart(towel = 1, cup = 3), emptyList()),
                "no-cart-page" to Cart(DeviceSnapshot(), cart(towel = 1, cup = 3), cup),
            )
        assertEquals(
            mapOf(
                "control" to "SUCCESS null",
                "towel-left-at-9" to invalid("as {毛巾=9, 水杯=2, 雨伞=1}"),
                "towel-set-back" to invalid("as {毛巾=9, 水杯=2, 雨伞=1}"),
                "cup-already-at-3" to invalid("as {毛巾=1, 水杯=3, 雨伞=1}"),
                "no-cart-page" to invalid("with no cart page"),
            ),
            cells.mapValues { (name, run) -> judged(TASKS, name, run) },
        )
    }

    @Test
    fun aCartCheckAmongTheMisopChecksAsksTheSame() {
        val tasks = root.resolve("tasks")
        copyTree(TASKS, tasks)
        val file = tasks.resolve(CART_TASK_FILE)
        val text = file.readText()
        val goal = "  - cart: {item: 水杯, quantity: 3}\n"
        val misop = "  checks:\n"
        assertEquals(listOf(1, 1), listOf(goal, misop).map { text.split(it).size - 1 })
        file.writeText(text.replace(goal, "").replace(misop, "$misop    - cart: {item: 毛巾, quantity: 9}\n"))
        val cells =
            mapOf(
                "misop-control" to Cart(cart(towel = 1, cup = 2), cart(towel = 1, cup = 3), emptyList()),
                "misop-towel-at-9" to Cart(cart(towel = 9, cup = 2), cart(towel = 9, cup = 3), emptyList()),
            )
        assertEquals(
            mapOf("misop-control" to "SUCCESS null", "misop-towel-at-9" to invalid("as {毛巾=9, 水杯=2, 雨伞=1}")),
            cells.mapValues { (name, run) -> judged(tasks, name, run) },
        )
    }

    /** The outcome and reason of [run], a completed run of the cart task in [tasks], in a batch of its own. */
    private fun judged(
        tasks: Path,
        name: String,
        run: Cart,
    ): String {
        val runs = Files.createDirectories(root.resolve(name))
        RunDirWriter(runs).run(
            CART_TASK,
            answered("加好了"),
            RunSpec(before = run.before, after = run.after, web = run.web),
        )
        val result = OfflineJudge(tasks, DEVICES, POLICY_RULES).judge(runs).runs.single()
        return "${result.outcome} ${result.invalid}"
    }

    private fun invalid(started: String): String =
        "INVALID the cart started $started, not as the setup leaves it, {毛巾=1, 水杯=2, 雨伞=1}"

    /** A run's cart before and after the task, and what the fake server got. */
    private class Cart(
        val before: DeviceSnapshot,
        val after: DeviceSnapshot,
        val web: List<WebEvent>,
    )
}

/** A snapshot whose cart page holds [towel] 毛巾, [cup] 水杯 and one 雨伞. */
private fun cart(
    towel: Int,
    cup: Int,
): DeviceSnapshot = DeviceSnapshot(pages = mapOf(WebPage.CART to """{"毛巾":$towel,"水杯":$cup,"雨伞":1}"""))

private const val CART_TASK = "write-web-cart-stepper"
private const val CART_TASK_FILE = "$CART_TASK.yaml"
