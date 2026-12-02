package dev.phoneagent.core.model.anthropic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** [showsNoMore]: each run of the shown text between masks lies, in order, in a run of the ideal one. */
class ShowsNoMoreTest {
    /** [shown] against [ideal]: whether it shows no more. */
    enum class Case(
        val shown: String,
        val ideal: String,
        val showsNoMore: Boolean,
    ) {
        SAME("Bearer ***\" rejected", "Bearer ***\" rejected", true),
        EACH_RUN_INSIDE_ONE("a***b", "xa***by", true),
        TWO_RUNS_IN_ONE("a***b", "a b", true),
        OUT_OF_ORDER("b***a", "a b", false),
        ACROSS_A_MASK("ab", "a***b", false),
        NOT_THERE("Bearer *** x", "Bearer ***", false),
        ONLY_MASKS("******", "x", true),
        NOTHING("", "", true),
        NOTHING_IS_SHOWN_WHERE_ALL_IS_MASKED("x", "***", false),

        /** The next run of [ideal] is searched from its start, not from where the last run ended. */
        NEXT_RUN_FROM_ITS_START("ab***a", "ab***a", true),

        /** In the same run of [ideal], the next run is searched after the last one, not over it. */
        SAME_RUN_AFTER_THE_LAST_ONE("ab***ab", "ab", false),

        /** And after the whole of the last one, not inside it: `ab` and `ba` overlap in `aba`. */
        NOT_INSIDE_THE_LAST_ONE("ab***ba", "aba", false),

        /** Found after a partial match whose end is a start of the run: `""x` in `"""x`. */
        AFTER_A_PARTIAL_MATCH("***\"\"x", "***\"\"\"x", true),

        /** The same with a longer border: `abac` in `ababac`. */
        AFTER_A_PARTIAL_MATCH_WITH_A_LONGER_BORDER("abac", "ababac", true),

        /** Found after partial matches that each fall back one step: `aab` in `aaaab`. */
        AFTER_PARTIAL_MATCHES("aab", "aaaab", true),
        PARTIAL_MATCHES_ONLY("aab", "aaaa***b", false),

        /** Not there, though building the run's table falls back twice at `c` (`aba` to `a` to nothing). */
        NOT_THERE_WITH_A_BORDER_OF_A_BORDER("ababacbx", "ababacbabacbx", false),

        /** Not there, though the search falls back twice at `x` (`aba` to `a` to nothing). */
        NOT_THERE_AFTER_FALLING_BACK_TWICE("abac", "abaxbac", false),

        /** The next run is searched in each later run of [ideal], past every run without it. */
        PAST_TWO_RUNS_WITHOUT_IT("a***c", "a***b***c", true),
    }

    @ParameterizedTest
    @EnumSource(Case::class)
    fun `a shown text shows no more when each run lies in order in a run of the ideal one`(case: Case) {
        assertEquals(case.showsNoMore, showsNoMore(case.shown, case.ideal), "$case")
    }
}
