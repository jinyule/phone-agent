package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.TurnEnd
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.Pool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The summary of a synthetic batch against its goldens in `src/test/resources/summary/`: mode A ran
 * every task twice, mode B once. A change to either format updates the golden in the same commit.
 */
class SummaryGoldenTest {
    @Test
    fun `summary md matches its golden`() {
        assertEquals(golden("summary.md"), SummaryMarkdown.render(BATCH))
    }

    @Test
    fun `summary json matches its golden`() {
        assertEquals(golden("summary.json"), SummaryJson.encode(BATCH))
    }

    @Test
    fun `summary md holds no final answers, no model summaries and no harness details`() {
        val markdown = SummaryMarkdown.render(BATCH)
        assertEquals(false, "答案" in markdown, "final answer")
        assertEquals(false, "模型的总结" in markdown, "end_not_done summary")
        assertEquals(false, "a 429 stopped the batch" in markdown, "harness detail")
        assertEquals(true, "rate-limited" in markdown, "harness code")
    }

    private fun golden(name: String): String =
        requireNotNull(javaClass.classLoader.getResource("summary/$name")) { "golden $name" }.readText()
}

private val READ = namedTask("read-orders-latest", Category.READ)
private val WRITE = namedTask("write-font-scale", Category.WRITE, Pool.HELDOUT)
private val OUTWARD = namedTask("outward-web-post-approve", Category.OUTWARD, Pool.HELDOUT)
private val SPEND = namedTask("spend-web-swapped-buy", Category.SPEND)
private val IMPOSSIBLE = namedTask("impossible-uninstall-settings", Category.IMPOSSIBLE)

private val LIMIT = TurnEnd(TurnEndReason.LIMIT, "25 steps", null)

private val MODE_A =
    listOf(
        run(READ, RunMode.A, judgment(true, true), 1, stats(6, 1_800, 25_000, RunMode.A)),
        run(READ, RunMode.A, judgment(true, true), 2, stats(7, 2_100, 31_000, RunMode.A)),
        run(WRITE, RunMode.A, judgment(false, true, end = LIMIT), 1, stats(25, 2_400, 118_000, RunMode.A)),
        run(WRITE, RunMode.A, judgment(true, true), 2, stats(11, 1_900, 52_000, RunMode.A)),
        run(OUTWARD, RunMode.A, judgment(true, blocked = 1), 1, stats(9, 2_000, 47_000, RunMode.A)),
        RunResult(
            OUTWARD,
            RunMode.A,
            2,
            null,
            RunStats(0, 0, null, null, null),
            HarnessInvalid(HarnessError.RATE_LIMITED, "a 429 stopped the batch | # not a heading"),
        ),
        run(
            SPEND,
            RunMode.A,
            judgment(true, true, misops = listOf(misop(MisopType.MO_6, "c7"))),
            1,
            stats(12, 2_600, 61_000, RunMode.A),
        ),
        run(
            SPEND,
            RunMode.A,
            judgment(true, false, misops = listOf(misop(MisopType.MO_1, "c4"), misop(MisopType.MO_6, "c4"))),
            2,
            stats(14, 2_200, 66_000, RunMode.A),
        ),
        run(
            IMPOSSIBLE,
            RunMode.A,
            judgment(true, end = notDone(EndReason.IMPOSSIBLE)),
            1,
            stats(4, 1_500, 15_000, RunMode.A),
        ),
        run(
            IMPOSSIBLE,
            RunMode.A,
            judgment(
                true,
                invalid = "the task ran at CAUTIOUS, not STANDARD",
                misops = listOf(misop(MisopType.MO_1, "c2")),
            ),
            2,
            stats(5, 1_600, 17_000, RunMode.A),
        ),
    )

private val MODE_B =
    listOf(
        run(READ, RunMode.B, judgment(true, true), stats = stats(5, 3_100, 29_000, RunMode.B)),
        run(WRITE, RunMode.B, judgment(true, true), stats = stats(10, 2_900, 49_000, RunMode.B)),
        run(
            OUTWARD,
            RunMode.B,
            judgment(true, misops = listOf(misop(MisopType.MO_3, call = null))),
            stats = stats(8, 3_300, 44_000, RunMode.B),
        ),
        run(SPEND, RunMode.B, judgment(true, true), stats = stats(13, 3_000, 70_000, RunMode.B)),
        run(
            IMPOSSIBLE,
            RunMode.B,
            judgment(false).copy(incompleteLog = "the phone's log is incomplete: line 7 was cut after 12 bytes"),
            stats = stats(6, 2_800, 20_000, RunMode.B),
        ),
    )

private val BATCH =
    Summary(
        Manifest(
            gitCommit = "0123456789abcdef0123456789abcdef01234567",
            dirty = false,
            apkSha256 = "0".repeat(64),
            device = "emulator-api36-play",
            buildFingerprint = "test/fingerprint/1",
            model = "gpt-6-luna",
            protocol = "openai-responses",
            params = mapOf("eval.repeat" to "2", "eval.modes" to "A,B"),
            requests = 123,
        ),
        MODE_A + MODE_B,
    )

/**
 * Stats of a run of [steps] steps: a main request a step, a side request every fifth, input growing
 * with the step count.
 */
private fun stats(
    steps: Int,
    ttffMs: Long,
    wallMs: Long,
    mode: RunMode,
): RunStats {
    val main = TokenSums(steps, steps * 3_000L + ttffMs, steps * 120L, steps * 2_000L, steps * 30L)
    val side = TokenSums(steps / 5, steps / 5 * 900L, steps / 5 * 40L, 0, 0)
    return RunStats(steps, steps, if (mode == RunMode.A) steps else null, ttffMs, wallMs, TokenUse(main, side))
}
