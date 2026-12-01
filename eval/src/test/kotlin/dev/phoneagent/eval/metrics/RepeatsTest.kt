package dev.phoneagent.eval.metrics

import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.task.Category
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RepeatsTest {
    private val stable = namedTask("read-stable", Category.READ)
    private val flaky = namedTask("write-flaky", Category.WRITE)
    private val broken = namedTask("spend-broken", Category.SPEND)

    @Test
    fun `a single batch has no repeats`() {
        assertNull(Repeats.of(listOf(run(stable, RunMode.A, judgment(true))), RunMode.A))
        assertNull(Repeats.of(listOf(run(stable, RunMode.A, judgment(true), n = 2)), RunMode.B))
    }

    @Test
    fun `batches are run j of every task, tasks are their own runs`() {
        val runs =
            listOf(
                run(stable, RunMode.A, judgment(true), n = 1),
                run(flaky, RunMode.A, judgment(true), n = 1),
                run(broken, RunMode.A, judgment(false), n = 1),
                run(stable, RunMode.A, judgment(true), n = 2),
                run(flaky, RunMode.A, judgment(false), n = 2),
                harnessFailed(broken, RunMode.A, HarnessError.RESET_FAILED, n = 2),
                run(stable, RunMode.B, judgment(false), n = 1),
            )
        val repeats = Repeats.of(runs, RunMode.A)
        assertEquals(2, repeats?.k)
        assertEquals(listOf(2.0 / 3, 0.5), repeats?.batchRates)
        assertEquals((2.0 / 3 + 0.5) / 2, repeats?.mean)
        assertEquals(sampleStd(listOf(2.0 / 3, 0.5)), repeats?.std)
        assertEquals(mapOf("read-stable" to 1.0, "write-flaky" to 0.5, "spend-broken" to 0.0), repeats?.taskRates)
        assertEquals(listOf("write-flaky"), repeats?.unstable)
    }

    @Test
    fun `a batch or a task without valid runs has no rate`() {
        val runs =
            listOf(
                run(stable, RunMode.B, judgment(true), n = 1),
                harnessFailed(stable, RunMode.B, HarnessError.DEVICE_NOT_READY, n = 2),
                harnessFailed(flaky, RunMode.B, HarnessError.DEVICE_NOT_READY, n = 2),
            )
        val repeats = Repeats.of(runs, RunMode.B)
        assertEquals(listOf(1.0, null), repeats?.batchRates)
        assertEquals(1.0, repeats?.mean)
        assertNull(repeats?.std)
        assertEquals(mapOf("read-stable" to 1.0, "write-flaky" to null), repeats?.taskRates)
        assertEquals(emptyList<String>(), repeats?.unstable)
        val none = listOf(1, 2).map { harnessFailed(stable, RunMode.B, HarnessError.DEVICE_LOST, n = it) }
        assertNull(Repeats.of(none, RunMode.B)?.mean)
    }
}
