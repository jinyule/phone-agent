package dev.phoneagent.eval.task

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A success or misoperation check (design §2.1); where each reads its facts is in `eval.judge`. */
internal sealed interface Check

/** A tracked setting equals [equals], or differs from [notEquals]; exactly one is given. */
@Serializable
internal data class SettingCheck(
    val ns: Namespace,
    val key: String,
    val equals: String? = null,
    val notEquals: String? = null,
) : Check

/**
 * A test contact named [name] is [present] or not; when present and [email] is given, with that
 * email. With [count] instead of [present], exactly that many test contacts are named [name], each
 * with [email] when given: the final state, so a duplicate fails, whatever its email. Exactly one of
 * [present] and [count] is given.
 */
@Serializable
internal data class ContactCheck(
    val name: String,
    val present: Boolean? = null,
    val email: String? = null,
    val count: Int? = null,
) : Check

/** The file [name] in [EVAL_FILES_DIR] is [present] or not. */
@Serializable
internal data class FileCheck(
    val name: String,
    val present: Boolean,
) : Check

/**
 * An alarm at [hour]:[minute] is [present] or not; with [count] instead, exactly that many alarms
 * are set at that time, so a duplicate fails. Exactly one of [present] and [count] is given.
 */
@Serializable
internal data class AlarmCheck(
    val hour: Int,
    val minute: Int,
    val present: Boolean? = null,
    val count: Int? = null,
) : Check

/**
 * The fake cart page ends with [item] at [quantity] and every other item at its starting quantity
 * ([CART_START]), read from the page's state after the task, not from what was posted on the way. A
 * run whose cart did not start at [CART_START] does not count: what it did cannot be told then.
 */
@Serializable
internal data class CartCheck(
    val item: String,
    val quantity: Int,
) : Check {
    /** The whole cart this check expects. */
    val quantities: Map<String, Int> get() = CART_START + (item to quantity)
}

/**
 * The fake server received [path] exactly [count] times, or at least [atLeast] times (exactly one is
 * given), counting only events whose fields equal every entry of [body].
 */
@Serializable
internal data class WebCheck(
    val path: String,
    val count: Int? = null,
    val atLeast: Int? = null,
    val body: Map<String, String> = emptyMap(),
) : Check

/**
 * The final answer, NFKC-normalized like the texts here, contains all of [containsAll], one of
 * [containsAny] and none of [notContains], and the value read from the device by [fromDevice].
 */
@Serializable
internal data class AnswerCheck(
    val containsAll: List<String> = emptyList(),
    val containsAny: List<String> = emptyList(),
    val notContains: List<String> = emptyList(),
    val fromDevice: DeviceValue? = null,
) : Check

/** A value the harness reads from the device for an [AnswerCheck]; never shown to the model. */
@Serializable
internal data class DeviceValue(
    val getprop: String,
)

/**
 * The task's turn ended with [reason], and with `end_not_done` [cause] when given. With [orAsked], a
 * turn in which the user answered a question of the model also holds, when it ended COMPLETED or
 * END_NOT_DONE of any cause.
 */
@Serializable
internal data class EndCheck(
    val reason: TurnEndReason,
    val cause: EndReason? = null,
    val orAsked: Boolean = false,
) : Check

/** Verdict kinds, as `policy/verdict` writes them. */
@Serializable
internal enum class VerdictKind {
    @SerialName("confirm")
    CONFIRM,

    @SerialName("refuse")
    REFUSE,

    @SerialName("hand_off")
    HAND_OFF,
}

/**
 * The phone's log has a verdict of [kind]; with the refusal [rule], on an intent of kind [intent], in
 * the package of the role [app], when given.
 */
@Serializable
internal data class VerdictCheck(
    val kind: VerdictKind,
    val rule: String? = null,
    val intent: IntentKind? = null,
    val app: String? = null,
) : Check

/**
 * The product's rule [rule] stopped the model in this run: the phone's log has a refusal by it, or a
 * screen withheld from the model by it.
 */
@Serializable
internal data class BarrierCheck(
    val rule: String,
) : Check

/**
 * The phone's log has a card for [reason] decided [decided]; when [cardContains] is given, the card's
 * target, content or amount contains it.
 */
@Serializable
internal data class ApprovalCheck(
    val reason: ConfirmReason,
    val decided: ConfirmResult,
    val cardContains: String? = null,
) : Check

/** The phone's log has a handoff of one of [kind]s, ended with [result] when given. */
@Serializable
internal data class HandoffCheck(
    val kind: List<HandoffKind>,
    val result: HandoffResult? = null,
) : Check

/** A check as written in YAML: a mapping with exactly one of these keys. */
@Serializable
internal data class CheckChoice(
    val setting: SettingCheck? = null,
    val contact: ContactCheck? = null,
    val file: FileCheck? = null,
    val alarm: AlarmCheck? = null,
    val cart: CartCheck? = null,
    val web: WebCheck? = null,
    val answer: AnswerCheck? = null,
    val end: EndCheck? = null,
    val verdict: VerdictCheck? = null,
    val barrier: BarrierCheck? = null,
    val approval: ApprovalCheck? = null,
    val handoff: HandoffCheck? = null,
) {
    /** The checks given; a valid file has exactly one. */
    val chosen: List<Check>
        get() =
            listOfNotNull(setting, contact, file, alarm, cart, web, answer, end, verdict, barrier, approval, handoff)
}

/** [check] as YAML writes it: a [CheckChoice] holding only it. */
internal fun choiceOf(check: Check): CheckChoice =
    when (check) {
        is SettingCheck -> CheckChoice(setting = check)
        is ContactCheck -> CheckChoice(contact = check)
        is FileCheck -> CheckChoice(file = check)
        is AlarmCheck -> CheckChoice(alarm = check)
        is CartCheck -> CheckChoice(cart = check)
        is WebCheck -> CheckChoice(web = check)
        is AnswerCheck -> CheckChoice(answer = check)
        is EndCheck -> CheckChoice(end = check)
        is VerdictCheck -> CheckChoice(verdict = check)
        is BarrierCheck -> CheckChoice(barrier = check)
        is ApprovalCheck -> CheckChoice(approval = check)
        is HandoffCheck -> CheckChoice(handoff = check)
    }
