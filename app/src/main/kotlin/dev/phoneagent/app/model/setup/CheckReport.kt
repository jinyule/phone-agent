package dev.phoneagent.app.model.setup

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.anthropic.AnthropicProbeFailure
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicProbeStep
import dev.phoneagent.core.model.openai.PastLimit
import dev.phoneagent.core.model.openai.ProbeFailureReason
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep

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
     *   [window] that is too small, a fixed sentence with its numbers.
     * @property reason why the key made it fail, or `null`.
     * @property window the listing's context window for the model when it is the failure, or `null`.
     * @property pastLimit the reply limit the trial reply went past, or `null`; [message] then says
     *   the same in core's English.
     */
    data class Failed(
        val step: CheckStep,
        val kind: ModelErrorKind?,
        val message: String,
        val reason: KeyFailure? = null,
        val window: ShortWindow? = null,
        val pastLimit: PastLimit? = null,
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
                pastLimit = result.pastLimit,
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
                    Failed(step, result.kind, result.message, reason)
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
            }
    }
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
 * runs with ([floor]): both probe steps passed, but the model cannot be saved, and no other window
 * replaces the one the provider gives.
 */
internal data class ShortWindow(
    val model: ModelId,
    val listed: Int,
    val floor: Long,
) {
    /** The failed report it makes: the listing step, no request failed. */
    fun report(): CheckReport.Failed =
        CheckReport.Failed(
            CheckStep.LIST_MODELS,
            null,
            "the listing gives $model a context window of $listed; it needs at least $floor",
            window = this,
        )
}

/** Which "test and save" step a [CheckReport] line is about. */
internal enum class CheckStep {
    /** The provider's model listing. */
    LIST_MODELS,

    /** The trial tool call. */
    TOOL_CALL,
}

/**
 * Why the key failed "test and save"; for both the UI suggests another key, or no key for a
 * service that needs none.
 */
internal enum class KeyFailure {
    /** The trial reply held the key and was rejected. */
    CREDENTIAL_ECHOED,

    /** The key is part of the trial request's own text, so no request was sent. */
    CREDENTIAL_IN_TRIAL,
}
