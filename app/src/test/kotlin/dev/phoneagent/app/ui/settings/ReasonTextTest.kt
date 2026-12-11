package dev.phoneagent.app.ui.settings

import dev.phoneagent.app.R
import dev.phoneagent.app.model.setup.CheckReport
import dev.phoneagent.app.model.setup.CheckStep
import dev.phoneagent.app.model.setup.KeyFailure
import dev.phoneagent.core.model.openai.ProbeFailureReason
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which text each reason "test and save" failed for gets, and where a ChatGPT plan's catalog stops it. */
class ReasonTextTest {
    @Test
    fun eachReasonHasItsOwnText() {
        assertEquals(R.string.reason_credential_echoed, reasonText(KeyFailure.CREDENTIAL_ECHOED))
        assertEquals(R.string.reason_credential_in_trial, reasonText(KeyFailure.CREDENTIAL_IN_TRIAL))
        assertEquals(R.string.reason_not_in_catalog, reasonText(KeyFailure.NOT_IN_CATALOG))
    }

    @Test
    fun aModelThePlansCatalogDoesNotShowFailsTheTrialAfterThePassedListing() {
        val failed =
            ProbeResult.Failed(ProbeStep.TOOL_CALL, null, "not in the catalog", ProbeFailureReason.NOT_IN_CATALOG)
        val report = CheckReport.of(failed)
        assertEquals(
            CheckReport.Failed(CheckStep.TOOL_CALL, null, "not in the catalog", KeyFailure.NOT_IN_CATALOG),
            report,
        )
        val steps = stepsOf(report)
        assertEquals(listOf(StepState.PASSED, StepState.FAILED), steps.map { it.state })
        assertEquals(R.string.reason_not_in_catalog, steps.last().reason)
        assertEquals(null, steps.last().message)
    }
}
