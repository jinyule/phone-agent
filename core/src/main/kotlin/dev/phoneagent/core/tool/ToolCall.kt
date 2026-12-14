package dev.phoneagent.core.tool

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ToolDef
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * A validated tool call ready to dispatch (phase1 §3.2). Built at the boundary from the model's
 * [Part.ToolCall] after its arguments parsed and passed the schema; calls that do not parse never
 * become a [ToolCall] (they get an [ToolStatus.INVALID_ARGS] result instead).
 *
 * @property id the model's call id.
 * @property taskId always present: stop, approval and cleanup are scoped to the task.
 * @property sessionId the session recording it.
 * @property name tool name.
 * @property args parsed arguments without `reason`.
 * @property reason the model's `reason` argument, in the user's language; shown as "what this step does".
 */
@Serializable
public data class ToolCall(
    val id: ToolCallId,
    val taskId: TaskId,
    val sessionId: SessionId,
    val name: String,
    val args: JsonObject,
    val reason: String,
) {
    init {
        require(ToolDef.NAME_PATTERN.matches(name)) { "Invalid tool name '$name'" }
        require(reason.isNotBlank()) { "Tool call $id: reason must not be blank" }
        require(REASON !in args) { "Tool call $id: `reason` belongs in ToolCall.reason, not args" }
    }

    /** Constants. */
    public companion object {
        /** Name of the argument every tool schema must declare (phase1 §5). */
        public const val REASON: String = "reason"
    }
}

/**
 * Outcome of a tool call. Content is model-visible; [details] and [control] are not.
 *
 * A result that shows a screen keeps the screen text in a [Part.Text] of its own: the tool's
 * lines (status, effect, failure reason, notes) are other texts, and the loop adds its notes as
 * texts after the content. [SCREEN_PART] and [SCREEN_FORM] name that text, so projections find
 * the screen by structure, never by reading the text. Checked when built and when read from the
 * log: the two keys come together, the index names a text of [content], the form is a
 * [ScreenForm.value], and [SCREEN] is there exactly when the form is a page or a diff. A text
 * right before an image, other than the screen part, is that image's note: client-side pruning
 * replaces the two together.
 *
 * @property status how the call ended.
 * @property content what the model reads: text and images only.
 * @property details structured data for `presentResult` and projections; never sent to the model.
 *   [SCREEN] names the screen [content] shows, when it shows one; [SCREEN_PART] and
 *   [SCREEN_FORM] the text that shows it.
 * @property control a signal to the loop (e.g. end the turn), or `null`; only on [ToolStatus.OK].
 */
@Serializable
public data class ToolResult(
    val status: ToolStatus,
    val content: List<Part>,
    val details: JsonObject? = null,
    val control: ToolControl? = null,
) {
    init {
        require(content.all { it is Part.Text || it is Part.Image }) {
            "ToolResult content may be text and images only"
        }
        require(control == null || status == ToolStatus.OK) { "Only an OK result may carry a control signal" }
        details?.let { checkScreenPart(content, it) }
    }

    /** Index in [content] of the text that shows a screen ([SCREEN_PART]), or `null` when none does. */
    public val screenPart: Int?
        get() = details?.let(::screenPartOf)

    /** What the text at [screenPart] holds ([SCREEN_FORM]), or `null` when no text shows a screen. */
    public val screenForm: ScreenForm?
        get() = details?.let(::screenFormOf)

    /** The model-facing part answering [id]; every status except [ToolStatus.OK] is an error. */
    public fun toPart(id: ToolCallId): Part.ToolResult = Part.ToolResult(id, content, isError = status != ToolStatus.OK)

    /** Shortcuts. */
    public companion object {
        /**
         * Key in [details] of the snapshot id (a string) of the screen [content] shows: the page,
         * diff or header the model reads. Absent when the result shows no screen. The runtime
         * counts a screen as seen by the model only when it was judged shown for the call and its
         * result names it here (policy-rules §6.4); a result that leaves it out only means later
         * results compare less with it.
         */
        public const val SCREEN: String = "screen"

        /**
         * Key in [details] of the index (a number) in [content] of the [Part.Text] that shows the
         * screen: the page, diff or note from [ScreenPresenter], and nothing else. Absent when no
         * text of the result shows a screen. Comes with [SCREEN_FORM].
         */
        public const val SCREEN_PART: String = "screenPart"

        /** Key in [details] of the [ScreenForm.value] of the text at [SCREEN_PART]. */
        public const val SCREEN_FORM: String = "screenForm"

        /** A successful text result. */
        public fun ok(text: String): ToolResult = ToolResult(ToolStatus.OK, listOf(Part.Text(text)))

        /** A failed result of [status] explained by [text]. */
        public fun failure(
            status: ToolStatus,
            text: String,
        ): ToolResult {
            require(status != ToolStatus.OK) { "failure() needs a failure status" }
            return ToolResult(status, listOf(Part.Text(text)))
        }
    }
}

/** [ToolResult.SCREEN_PART] of [details] when it is a JSON integer, else `null`. */
private fun screenPartOf(details: JsonObject): Int? =
    (details[ToolResult.SCREEN_PART] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

/** [ToolResult.SCREEN_FORM] of [details] when it is a known form, else `null`. */
private fun screenFormOf(details: JsonObject): ScreenForm? =
    (details[ToolResult.SCREEN_FORM] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(ScreenForm::of)

/** The checks of [ToolResult] on the screen part [details] names in [content]. */
private fun checkScreenPart(
    content: List<Part>,
    details: JsonObject,
) {
    val part = details[ToolResult.SCREEN_PART]
    val form = details[ToolResult.SCREEN_FORM]
    require((part == null) == (form == null)) {
        "details.${ToolResult.SCREEN_PART} and details.${ToolResult.SCREEN_FORM} come together"
    }
    if (part == null) return
    require(screenPartOf(details)?.let(content::getOrNull) is Part.Text) {
        "details.${ToolResult.SCREEN_PART} must be the index of a text of the content, got $part"
    }
    val shown =
        requireNotNull(screenFormOf(details)) {
            "details.${ToolResult.SCREEN_FORM} must be one of ${ScreenForm.entries.map { it.value }}, got $form"
        }
    require((shown == ScreenForm.NOTE) == (details[ToolResult.SCREEN] == null)) {
        "details.${ToolResult.SCREEN} names the screen of a page or a diff, and is absent with a note"
    }
}

/** Names the text at [index] of the content as the screen part, holding [form] (`ToolResult.SCREEN_PART`). */
internal fun JsonObjectBuilder.putScreenPart(
    index: Int,
    form: ScreenForm,
) {
    put(ToolResult.SCREEN_PART, index)
    put(ToolResult.SCREEN_FORM, form.value)
}

/** How a tool call ended. Statuses after [SKIPPED] are written by the loop, not by tools. */
@Serializable
public enum class ToolStatus {
    /** Done. */
    OK,

    /** The tool ran and reports a failure, or threw. */
    ERROR,

    /**
     * Refused, not attempted: by the PolicyEngine, or by a device-side guard (e.g. an action on this
     * app's own UI). The content explains to the model.
     */
    REFUSED,

    /** Arguments did not parse or did not match the schema. */
    INVALID_ARGS,

    /**
     * The tool did not finish within its timeout. It may have taken effect: its card shows
     * `StepState.UNKNOWN`, or `StepState.FAILED` for a tool that cannot change the phone (it only
     * reads and moves no app between the screens; hand_to_user moves one, so it shows UNKNOWN).
     */
    TIMEOUT,

    /**
     * The task was stopped (any `StopCause`) while the call had no result yet. The model sees only
     * the text and the error flag, so the text tells the cases apart, decided by the persisted
     * `tool/started`, not by whether the call was dispatched:
     *
     * | at the stop | result | text the model sees |
     * |---|---|---|
     * | no `tool/started` | CANCELLED | it did not run |
     * | `tool/started`, no result | CANCELLED | it may have taken effect: observe, then decide on a retry |
     * | a `tool/result` already | that result | no second result |
     *
     * The card of a CANCELLED call follows the same `tool/started`: `StepState.NOT_RUN` without
     * one, `StepState.UNKNOWN` (it may have taken effect) with one. A tool that cannot change the
     * phone (see [TIMEOUT]) shows `StepState.FAILED` in both rows.
     */
    CANCELLED,

    /**
     * Not run, never dispatched (no `tool/call`, no policy verdict): only the first call of a reply
     * is executed (phase1 §5), or the reply was cut off at the output cap and its arguments may be
     * incomplete (`ChatResponse.stopReason`).
     */
    SKIPPED,

    /**
     * Repair (D14): the call needed a result and had none, and it has no `tool/started`, so it did
     * not run; dispatched or not.
     */
    NOT_STARTED,

    /** Repair (D14): the call has a `tool/started` but no result; it may have taken effect. Observe first. */
    OUTCOME_UNKNOWN,
}
