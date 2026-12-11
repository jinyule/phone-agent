package dev.phoneagent.app.model.setup

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.anthropic.AnthropicPastLimit
import dev.phoneagent.core.model.anthropic.AnthropicProbeFailure
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicProbeStep
import dev.phoneagent.core.model.anthropic.AnthropicReplyLimit
import dev.phoneagent.core.model.anthropic.AnthropicTrialProblem
import dev.phoneagent.core.model.openai.PastLimit
import dev.phoneagent.core.model.openai.ProbeFailureReason
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep
import dev.phoneagent.core.model.openai.ProbeTrialProblem
import dev.phoneagent.core.model.openai.ReplyLimit

/**
 * What core's "test and save" found for one model, whatever the protocol: what the settings page
 * and the debug status show. Core gives each protocol its own result type ([ProbeResult] for the
 * OpenAI protocols, [AnthropicProbeResult] for Anthropic Messages); this is the part they share.
 * What a protocol saves besides (the OpenAI request options) stays with the run.
 */
internal sealed interface CheckReport {
    /**
     * Both steps passed.
     *
     * @property models the provider's listing, or `null` when it has none.
     * @property capabilities the input capabilities with the verified tool call.
     * @property candidateListed whether the listing names the model; `null` when that is not known.
     */
    data class Passed(
        val models: List<ListedEntry>?,
        val capabilities: ModelCapabilities,
        val candidateListed: Boolean?,
    ) : CheckReport

    /**
     * A step failed.
     *
     * @property step which one.
     * @property kind the classified error, or `null` when no request failed.
     * @property message what went wrong, with the provider's own words (masked by core); for a
     *   [window] that is too small, core's fixed sentence with its numbers.
     * @property reason why the key made it fail, or `null`.
     * @property window the listing's context window for the model when it is the failure, or `null`.
     * @property trial what was wrong with the trial reply when it came back but was not the trial
     *   call, or `null`; [message] then says the same in core's English.
     * @property pastLimit the reply limit the trial reply went past, or `null`; [message] then says
     *   the same in core's English.
     */
    data class Failed(
        val step: CheckStep,
        val kind: ModelErrorKind?,
        val message: String,
        val reason: KeyFailure? = null,
        val window: ShortWindow? = null,
        val trial: TrialProblem? = null,
        val pastLimit: PastReplyLimit? = null,
    ) : CheckReport

    companion object {
        /** The report of a passed OpenAI-protocol result. */
        fun of(result: ProbeResult.Passed): Passed =
            Passed(
                result.models?.map { ListedEntry(it.id, it.contextTokens, it.vision) },
                result.capabilities,
                result.candidateListed,
            )

        /** The report of a failed OpenAI-protocol result. */
        fun of(result: ProbeResult.Failed): Failed =
            Failed(
                stepOf(result.step),
                result.kind,
                result.message,
                result.reason?.let(::keyFailureOf),
                window = result.window?.let { ShortWindow(it.model, it.listed, it.floor) },
                trial = result.trial?.let(::trialOf),
                pastLimit = result.pastLimit?.let(::pastOf),
            )

        /** The report of an Anthropic Messages result. */
        fun of(result: AnthropicProbeResult): CheckReport =
            when (result) {
                is AnthropicProbeResult.Passed -> {
                    Passed(
                        result.models?.map { ListedEntry(it.id, it.contextTokens, it.vision) },
                        result.capabilities,
                        result.candidateListed,
                    )
                }

                is AnthropicProbeResult.Failed -> {
                    val step =
                        when (result.step) {
                            AnthropicProbeStep.LIST_MODELS -> CheckStep.LIST_MODELS
                            AnthropicProbeStep.TOOL_CALL -> CheckStep.TOOL_CALL
                        }
                    val reason =
                        when (result.reason) {
                            AnthropicProbeFailure.CREDENTIAL_ECHOED -> KeyFailure.CREDENTIAL_ECHOED
                            AnthropicProbeFailure.CREDENTIAL_IN_TRIAL -> KeyFailure.CREDENTIAL_IN_TRIAL
                            null -> null
                        }
                    Failed(
                        step,
                        result.kind,
                        result.message,
                        reason,
                        window = result.window?.let { ShortWindow(it.model, it.listed, it.floor) },
                        trial = result.trial?.let(::trialOf),
                        pastLimit = result.pastLimit?.let(::pastOf),
                    )
                }
            }

        private fun stepOf(step: ProbeStep): CheckStep =
            when (step) {
                ProbeStep.LIST_MODELS -> CheckStep.LIST_MODELS
                ProbeStep.TOOL_CALL -> CheckStep.TOOL_CALL
            }

        private fun keyFailureOf(reason: ProbeFailureReason): KeyFailure =
            when (reason) {
                ProbeFailureReason.CREDENTIAL_ECHOED -> KeyFailure.CREDENTIAL_ECHOED
                ProbeFailureReason.CREDENTIAL_IN_TRIAL -> KeyFailure.CREDENTIAL_IN_TRIAL
                ProbeFailureReason.NOT_IN_CATALOG -> KeyFailure.NOT_IN_CATALOG
            }

        private fun trialOf(problem: ProbeTrialProblem): TrialProblem =
            when (problem) {
                is ProbeTrialProblem.NotFinished -> TrialProblem.NotFinished(problem.stop)
                is ProbeTrialProblem.NoToolCall -> TrialProblem.NoToolCall(problem.textChars)
                ProbeTrialProblem.WrittenAsText -> TrialProblem.WrittenAsText
                ProbeTrialProblem.WrongArguments -> TrialProblem.WrongArguments
            }

        private fun trialOf(problem: AnthropicTrialProblem): TrialProblem =
            when (problem) {
                is AnthropicTrialProblem.NotFinished -> TrialProblem.NotFinished(problem.stop)
                is AnthropicTrialProblem.NoToolCall -> TrialProblem.NoToolCall(problem.textChars)
                AnthropicTrialProblem.WrongArguments -> TrialProblem.WrongArguments
            }

        private fun pastOf(past: PastLimit): PastReplyLimit =
            PastReplyLimit(
                when (past.limit) {
                    ReplyLimit.LINE -> ReplyLimitKind.LINE
                    ReplyLimit.REPLY -> ReplyLimitKind.REPLY
                },
                past.bytes,
            )

        private fun pastOf(past: AnthropicPastLimit): PastReplyLimit =
            PastReplyLimit(
                when (past.limit) {
                    AnthropicReplyLimit.LINE -> ReplyLimitKind.LINE
                    AnthropicReplyLimit.REPLY -> ReplyLimitKind.REPLY
                },
                past.bytes,
            )
    }
}

/**
 * The trial reply went past [limit] of the adapters' reply limits, whatever the protocol; that
 * limit was [bytes] long ([CheckReport.Failed.pastLimit]).
 */
internal data class PastReplyLimit(
    val limit: ReplyLimitKind,
    val bytes: Long,
)

/** Which reply limit a [PastReplyLimit] is. */
internal enum class ReplyLimitKind {
    /** The longest line. */
    LINE,

    /** The whole reply. */
    REPLY,
}

/**
 * What was wrong with a trial reply that came back but was not the trial call, whatever the
 * protocol ([CheckReport.Failed.trial]). Only the OpenAI protocols recover calls from the answer
 * text, so only they report [WrittenAsText].
 */
internal sealed interface TrialProblem {
    /** The reply ended for [stop], not as the trial's tool call, so the call is not verified. */
    data class NotFinished(
        val stop: StopReason,
    ) : TrialProblem

    /** The model answered with [textChars] characters of text and did not call the trial tool. */
    data class NoToolCall(
        val textChars: Int,
    ) : TrialProblem

    /** The model wrote the trial call into its answer text instead of calling the tool. */
    data object WrittenAsText : TrialProblem

    /** The trial tool got arguments without the token it was asked for. */
    data object WrongArguments : TrialProblem
}

/**
 * A model from the provider's listing. Capability fields are `null` when the listing does not say.
 *
 * @property id the wire model name.
 * @property contextTokens its context window, or `null`.
 * @property vision whether it accepts images, or `null`.
 */
internal data class ListedEntry(
    val id: ModelId,
    val contextTokens: Int? = null,
    val vision: Boolean? = null,
)

/**
 * The provider's listing gives [model] a context window ([listed]) smaller than the smallest it
 * runs with ([floor]), whatever the protocol: the model fails at the listing step and its trial is
 * not sent, since no other window replaces the one the provider gives. Either number is `null` when
 * core left it out: its decimal text held the key the check sent, and the screen then shows neither.
 */
internal data class ShortWindow(
    val model: ModelId,
    val listed: Int?,
    val floor: Long?,
)

/** Which "test and save" step a [CheckReport] line is about. */
internal enum class CheckStep {
    /** The provider's model listing. */
    LIST_MODELS,

    /** The trial tool call. */
    TOOL_CALL,
}

/**
 * Why "test and save" failed for a reason of the credential, not of a request: for the first two
 * the UI suggests another key, or no key for a service that needs none; for [NOT_IN_CATALOG] it
 * asks for a model the signed-in ChatGPT account lists.
 */
internal enum class KeyFailure {
    /** The trial reply held the key and was rejected. */
    CREDENTIAL_ECHOED,

    /** The key is part of the trial request's own text, so no request was sent. */
    CREDENTIAL_IN_TRIAL,

    /** A ChatGPT plan's catalog does not show the candidate, so no trial request was sent. */
    NOT_IN_CATALOG,
}
