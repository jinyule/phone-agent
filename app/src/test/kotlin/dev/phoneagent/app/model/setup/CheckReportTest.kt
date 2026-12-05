package dev.phoneagent.app.model.setup

import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.anthropic.AnthropicListedModel
import dev.phoneagent.core.model.anthropic.AnthropicPastLimit
import dev.phoneagent.core.model.anthropic.AnthropicProbeFailure
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicProbeStep
import dev.phoneagent.core.model.anthropic.AnthropicReplyLimit
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.model.anthropic.AnthropicTrialProblem
import dev.phoneagent.core.model.openai.ListedModel
import dev.phoneagent.core.model.openai.PastLimit
import dev.phoneagent.core.model.openai.ProbeFailureReason
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep
import dev.phoneagent.core.model.openai.ProbeTrialProblem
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
    fun aFailurePastAReplyLimitKeepsWhichLimitAndItsSizeOnEitherProtocol() {
        val openAi =
            listOf(PastLimit(ReplyLimit.LINE, LINE_BYTES), PastLimit(ReplyLimit.REPLY, REPLY_BYTES)).map {
                CheckReport.of(ProbeResult.Failed(ProbeStep.TOOL_CALL, null, "too long", pastLimit = it)).pastLimit
            }
        val anthropic =
            listOf(
                AnthropicPastLimit(AnthropicReplyLimit.LINE, LINE_BYTES),
                AnthropicPastLimit(AnthropicReplyLimit.REPLY, REPLY_BYTES),
            ).map {
                val failed =
                    AnthropicProbeResult.Failed(
                        AnthropicProbeStep.TOOL_CALL,
                        ModelErrorKind.BAD_RESPONSE,
                        "too long",
                        pastLimit = it,
                    )
                (CheckReport.of(failed) as CheckReport.Failed).pastLimit
            }
        val expected =
            listOf(PastReplyLimit(ReplyLimitKind.LINE, LINE_BYTES), PastReplyLimit(ReplyLimitKind.REPLY, REPLY_BYTES))
        assertEquals(expected, openAi)
        assertEquals(expected, anthropic)
        assertEquals(
            CheckReport.Failed(CheckStep.TOOL_CALL, ModelErrorKind.BAD_RESPONSE, "too long", pastLimit = expected[0]),
            CheckReport.of(
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.TOOL_CALL,
                    ModelErrorKind.BAD_RESPONSE,
                    "too long",
                    pastLimit = AnthropicPastLimit(AnthropicReplyLimit.LINE, LINE_BYTES),
                ),
            ),
        )
    }

    @Test
    fun anAnthropicPassKeepsTheListingTheCapabilitiesAndWhetherTheModelIsListed() {
        val listed =
            listOf(AnthropicListedModel(ModelId("a"), 200_000, vision = true), AnthropicListedModel(ModelId("b")))
        val settings = AnthropicSettings.defaultsFor(SettingsFixtures.gateway, ModelId("a"))
        assertEquals(
            CheckReport.Passed(
                listOf(ListedEntry(ModelId("a"), 200_000, vision = true), ListedEntry(ModelId("b"))),
                capabilities,
                candidateListed = true,
            ),
            CheckReport.of(AnthropicProbeResult.Passed(listed, capabilities, candidateListed = true, settings)),
        )
        assertEquals(
            CheckReport.Passed(null, capabilities, null),
            CheckReport.of(AnthropicProbeResult.Passed(null, capabilities, null, settings)),
        )
    }

    @Test
    fun anAnthropicFailureKeepsItsStepKindMessageAndReason() {
        assertEquals(
            CheckReport.Failed(CheckStep.LIST_MODELS, ModelErrorKind.AUTH, "authentication failed"),
            CheckReport.of(
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.LIST_MODELS,
                    ModelErrorKind.AUTH,
                    "authentication failed",
                ),
            ),
        )
        assertEquals(
            CheckReport.Failed(CheckStep.TOOL_CALL, null, "fixed", KeyFailure.CREDENTIAL_IN_TRIAL),
            CheckReport.of(
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.TOOL_CALL,
                    null,
                    "fixed",
                    AnthropicProbeFailure.CREDENTIAL_IN_TRIAL,
                ),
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
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.TOOL_CALL,
                    ModelErrorKind.BAD_RESPONSE,
                    "echoed",
                    AnthropicProbeFailure.CREDENTIAL_ECHOED,
                ),
            ),
        )
    }

    @Test
    fun eachTrialProblemOfEitherProtocolKeepsItsKindAndNumbers() {
        val openAi =
            listOf(
                ProbeTrialProblem.NotFinished(StopReason.MAX_TOKENS),
                ProbeTrialProblem.NotFinished(StopReason.OTHER),
                ProbeTrialProblem.NoToolCall(19),
                ProbeTrialProblem.NoToolCall(0),
                ProbeTrialProblem.WrittenAsText,
                ProbeTrialProblem.WrongArguments,
            ).map { CheckReport.of(ProbeResult.Failed(ProbeStep.TOOL_CALL, null, "english", trial = it)).trial }
        val anthropic =
            listOf(
                AnthropicTrialProblem.NotFinished(StopReason.MAX_TOKENS),
                AnthropicTrialProblem.NotFinished(StopReason.END_TURN),
                AnthropicTrialProblem.NoToolCall(18),
                AnthropicTrialProblem.WrongArguments,
            ).map {
                CheckReport.of(AnthropicProbeResult.Failed(AnthropicProbeStep.TOOL_CALL, null, "english", trial = it))
            }.map { (it as CheckReport.Failed).trial }
        assertEquals(
            listOf(
                TrialProblem.NotFinished(StopReason.MAX_TOKENS),
                TrialProblem.NotFinished(StopReason.OTHER),
                TrialProblem.NoToolCall(19),
                TrialProblem.NoToolCall(0),
                TrialProblem.WrittenAsText,
                TrialProblem.WrongArguments,
            ),
            openAi,
        )
        assertEquals(
            listOf(
                TrialProblem.NotFinished(StopReason.MAX_TOKENS),
                TrialProblem.NotFinished(StopReason.END_TURN),
                TrialProblem.NoToolCall(18),
                TrialProblem.WrongArguments,
            ),
            anthropic,
        )
        assertEquals(
            CheckReport.Failed(CheckStep.TOOL_CALL, null, "english", trial = TrialProblem.WrongArguments),
            CheckReport.of(
                ProbeResult.Failed(ProbeStep.TOOL_CALL, null, "english", trial = ProbeTrialProblem.WrongArguments),
            ),
        )
    }
}

private const val LINE_BYTES = 16L * 1024 * 1024
private const val REPLY_BYTES = 32L * 1024 * 1024
