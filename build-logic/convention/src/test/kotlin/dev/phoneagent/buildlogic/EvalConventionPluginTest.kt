package dev.phoneagent.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The packages `phoneagent.eval` gives Kover's critical variant. Applying the plugin needs Kover,
 * which this module's tests do not have; that each package exists is checked by
 * `koverVerifyCritical` itself ([requireCriticalClasses]).
 */
class EvalConventionPluginTest {
    @Test
    fun theJudgeAndTheRemoteToolsNeedFullBranchCoverage() {
        assertEquals(listOf("dev.phoneagent.eval.judge", "dev.phoneagent.eval.remote"), EVAL_CRITICAL_PACKAGES)
    }
}
