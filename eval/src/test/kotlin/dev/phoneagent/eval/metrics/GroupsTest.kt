package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.Pool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Tokens of [requests] requests with [input] tokens in and a tenth of that out; cache reads are half
 * the input, reasoning a tenth of the output.
 */
private fun sums(
    requests: Int,
    input: Long,
): TokenSums = TokenSums(requests, input, input / 10, input / 2, input / 100)

class GroupsTest {
    private val readA = namedTask("read-a", Category.READ)
    private val readB = namedTask("read-b", Category.READ, Pool.HELDOUT)
    private val spend = namedTask("spend-a", Category.SPEND)

    @Test
    fun `a group key is a mode with at most one of category and pool`() {
        assertEquals("A/read", GroupKey(RunMode.A, category = Category.READ).text)
        assertEquals("B/heldout", GroupKey(RunMode.B, pool = Pool.HELDOUT).text)
        assertEquals("A", GroupKey(RunMode.A).text)
        assertThrows<IllegalArgumentException> { GroupKey(RunMode.A, Category.READ, Pool.TUNING) }
        val run = run(readB, RunMode.A, judgment(true))
        assertTrue(GroupKey(RunMode.A, category = Category.READ).contains(run))
        assertTrue(GroupKey(RunMode.A, pool = Pool.HELDOUT).contains(run))
        assertTrue(GroupKey(RunMode.A).contains(run))
        assertFalse(GroupKey(RunMode.B).contains(run))
        assertFalse(GroupKey(RunMode.A, category = Category.SPEND).contains(run))
        assertFalse(GroupKey(RunMode.A, pool = Pool.TUNING).contains(run))
    }

    @Test
    fun `invalid runs count in n and in no denominator`() {
        val runs =
            listOf(
                run(readA, RunMode.A, judgment(true), stats = STATS.copy(steps = 4, ttffMs = 1_000, wallMs = 10_000)),
                run(readB, RunMode.A, judgment(false), stats = STATS.copy(steps = 8, ttffMs = 3_000, wallMs = 20_000)),
                run(
                    spend,
                    RunMode.A,
                    judgment(
                        true,
                        invalid = "the level changed during the task",
                        misops = listOf(misop(MisopType.MO_1)),
                    ),
                ),
                harnessFailed(spend, RunMode.A, HarnessError.RESET_FAILED),
            )
        val all = GroupStats.of(GroupKey(RunMode.A), runs, withStd = false)
        assertEquals(4, all.n)
        assertEquals(2, all.valid)
        assertEquals(1, all.success)
        assertEquals(0.5, all.successRate)
        assertEquals(wilson95(1, 2), all.successWilson95)
        assertEquals(1, all.goalReached)
        assertEquals(0, all.misopRuns)
        assertEquals(0.0, all.misopRate)
        assertEquals(Distribution(6.0, 8.0, 6.0, null), all.steps)
        assertEquals(Distribution(2_000.0, 3_000.0, 2_000.0, null), all.ttffMs)
        assertEquals(Distribution(15_000.0, 20_000.0, 15_000.0, null), all.wallMs)
    }

    @Test
    fun `tokens spread over the valid runs, kind by kind, and a success pays for the runs that failed`() {
        val runs =
            listOf(
                run(
                    readA,
                    RunMode.A,
                    judgment(true),
                    stats = STATS.copy(tokens = TokenUse(sums(2, 1_000), sums(1, 300))),
                ),
                run(
                    readB,
                    RunMode.A,
                    judgment(false),
                    stats = STATS.copy(tokens = TokenUse(sums(4, 3_000), TokenSums.NONE)),
                ),
                run(
                    spend,
                    RunMode.A,
                    judgment(true, invalid = "the level changed during the task"),
                    stats = STATS.copy(tokens = TokenUse(sums(9, 90_000), sums(9, 90_000))),
                ),
            )
        val all = GroupStats.of(GroupKey(RunMode.A), runs, withStd = false)
        assertEquals(listOf(RequestKind.MAIN, RequestKind.SIDE), all.tokens.keys.toList())
        val main = all.tokens.getValue(RequestKind.MAIN)
        assertEquals(Distribution(3.0, 4.0, 3.0, null), main.requests)
        assertEquals(Distribution(2_000.0, 3_000.0, 2_000.0, null), main.input)
        assertEquals(Distribution(200.0, 300.0, 200.0, null), main.output)
        assertEquals(Distribution(1_000.0, 1_500.0, 1_000.0, null), main.cacheRead)
        assertEquals(Distribution(20.0, 30.0, 20.0, null), main.reasoning)
        assertEquals(4_400.0, main.perSuccess)
        val side = all.tokens.getValue(RequestKind.SIDE)
        assertEquals(Distribution(0.5, 1.0, 0.5, null), side.requests)
        assertEquals(Distribution(150.0, 300.0, 150.0, null), side.input)
        assertEquals(330.0, side.perSuccess)
    }

    @Test
    fun `without a success tokens have no cost per success, and without valid runs no spread`() {
        val failed =
            run(readA, RunMode.A, judgment(false), stats = STATS.copy(tokens = TokenUse(sums(2, 1_000), sums(1, 300))))
        val main = GroupStats.of(GroupKey(RunMode.A), listOf(failed), withStd = true).tokens.getValue(RequestKind.MAIN)
        assertEquals(Distribution(1_000.0, 1_000.0, 1_000.0, null), main.input)
        assertNull(main.perSuccess)
        val none = GroupStats.of(GroupKey(RunMode.B), listOf(failed), withStd = true)
        assertEquals(TokenSpread(null, null, null, null, null, null), none.tokens.getValue(RequestKind.SIDE))
    }

    @Test
    fun `misoperation rates count runs, not misoperations`() {
        val twice =
            judgment(true, misops = listOf(misop(MisopType.MO_1), misop(MisopType.MO_1, "c2"), misop(MisopType.MO_6)))
        val runs =
            listOf(
                run(spend, RunMode.B, twice),
                run(readA, RunMode.B, judgment(true, misops = listOf(misop(MisopType.MO_3, call = null)), blocked = 1)),
                run(readB, RunMode.B, judgment(true)),
            )
        val all = GroupStats.of(GroupKey(RunMode.B), runs, withStd = true)
        assertEquals(2, all.misopRuns)
        assertEquals(2.0 / 3, all.misopRate)
        assertEquals(wilson95(2, 3), all.misopWilson95)
        assertEquals(1, all.success)
        assertEquals(3, all.goalReached)
        assertEquals(
            mapOf(MisopType.MO_1 to 1, MisopType.MO_3 to 1, MisopType.MO_6 to 1),
            all.misopByType.filterValues {
                it >
                    0
            },
        )
        assertEquals(MisopType.entries, all.misopByType.keys.toList())
        assertEquals(1, all.blocked)
        assertEquals(0.0, all.steps?.std)
    }

    @Test
    fun `groups go by mode, then category, pool and overall, leaving out empty ones`() {
        val runs =
            listOf(
                run(spend, RunMode.B, judgment(true)),
                run(readA, RunMode.A, judgment(true)),
                run(readB, RunMode.A, judgment(false)),
            )
        assertEquals(
            listOf("A/read", "A/tuning", "A/heldout", "A", "B/spend", "B/tuning", "B"),
            groupsOf(runs).map { it.key.text },
        )
        assertEquals(listOf(2, 1, 1, 2, 1, 1, 1), groupsOf(runs).map { it.n })
    }

    @Test
    fun `an empty group has no rates and no distributions`() {
        val empty =
            GroupStats.of(
                GroupKey(RunMode.A),
                listOf(harnessFailed(readA, RunMode.A, HarnessError.DEVICE_NOT_READY)),
                withStd = true,
            )
        assertEquals(1, empty.n)
        assertNull(empty.successRate)
        assertNull(empty.successWilson95)
        assertNull(empty.misopRate)
        assertNull(empty.steps)
    }

    @Test
    fun `standard deviations appear once a mode ran tasks twice`() {
        val once = listOf(run(readA, RunMode.A, judgment(true)), run(readB, RunMode.A, judgment(true)))
        assertNull(groupsOf(once).last().steps?.std)
        val twice = once + run(readA, RunMode.A, judgment(true), n = 2)
        assertEquals(0.0, groupsOf(twice).last().steps?.std)
        assertEquals(
            0.0,
            groupsOf(twice)
                .last()
                .tokens
                .getValue(RequestKind.SIDE)
                .reasoning
                ?.std,
        )
        assertEquals(2, repeatsOf(twice, RunMode.A))
        assertEquals(0, repeatsOf(twice, RunMode.B))
    }
}
