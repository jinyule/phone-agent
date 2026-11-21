package dev.phoneagent.app.model.setup

import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.openai.ListedModel
import dev.phoneagent.core.model.openai.PastLimit
import dev.phoneagent.core.model.openai.ProbeFailureReason
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep
import dev.phoneagent.core.model.openai.ReplyLimit
import dev.phoneagent.core.model.openai.WireOptions
import org.junit.Assert.assertEquals
import org.junit.Test

/** The app's report of what core's "test and save" found, from each protocol's result. */
class CheckReportTest {
    private val capabilities =
        ModelCapabilities(
            tools = true,
            vision = false,
            contextTokens = 64_000,
            verified = setOf(VerifiedCapability.TOOL_CALL),
        )

    @Test
    fun anOpenAiPassKeepsTheListingTheCapabilitiesAndWhetherTheModelIsListed() {
        val listed =
            listOf(
                ListedModel(ModelId("a"), contextTokens = 8_192, vision = true, tools = true),
                ListedModel(ModelId("b")),
            )
        val wire = WireOptions.defaultsFor(SettingsFixtures.profile)
        assertEquals(
            CheckReport.Passed(
                listOf(ListedEntry(ModelId("a"), 8_192, vision = true), ListedEntry(ModelId("b"))),
                capabilities,
                candidateListed = false,
            ),
            CheckReport.of(ProbeResult.Passed(listed, capabilities, candidateListed = false, wire = wire)),
        )
        assertEquals(
            CheckReport.Passed(null, capabilities, null),
            CheckReport.of(ProbeResult.Passed(null, capabilities, null, wire)),
        )
    }

    @Test
    fun anOpenAiFailureKeepsItsStepKindMessageAndReason() {
        assertEquals(
            CheckReport.Failed(CheckStep.LIST_MODELS, ModelErrorKind.AUTH, "authentication failed"),
            CheckReport.of(ProbeResult.Failed(ProbeStep.LIST_MODELS, ModelErrorKind.AUTH, "authentication failed")),
        )
        assertEquals(
            CheckReport.Failed(CheckStep.TOOL_CALL, null, "fixed", KeyFailure.CREDENTIAL_IN_TRIAL),
            CheckReport.of(
                ProbeResult.Failed(ProbeStep.TOOL_CALL, null, "fixed", ProbeFailureReason.CREDENTIAL_IN_TRIAL),
            ),
        )
        assertEquals(
            CheckReport.Failed(
                CheckStep.TOOL_CALL,
                ModelErrorKind.BAD_RESPONSE,
                "echoed",
                KeyFailure.CREDENTIAL_ECHOED,
            ),
            CheckReport.of(
                ProbeResult.Failed(
                    ProbeStep.TOOL_CALL,
                    ModelErrorKind.BAD_RESPONSE,
                    "echoed",
                    ProbeFailureReason.CREDENTIAL_ECHOED,
                ),
            ),
        )
    }

    @Test
    fun anOpenAiFailurePastAReplyLimitKeepsTheLimit() {
        val past = PastLimit(ReplyLimit.LINE, LINE_BYTES)
        assertEquals(
            CheckReport.Failed(CheckStep.TOOL_CALL, ModelErrorKind.BAD_RESPONSE, "too long", pastLimit = past),
            CheckReport.of(
                ProbeResult.Failed(ProbeStep.TOOL_CALL, ModelErrorKind.BAD_RESPONSE, "too long", pastLimit = past),
            ),
        )
    }
}

private const val LINE_BYTES = 16L * 1024 * 1024
