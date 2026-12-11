package dev.phoneagent.eval.task

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ConfirmReason
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One evaluation task, `eval/tasks/<id>.yaml` (design §2.1). A value of this type comes from
 * [TaskLoader], which rejects every file that breaks a rule in [TaskRules]; code that reads a task
 * relies on those rules (one choice per step and check, roles listed in [apps]).
 *
 * @property id the file name without `.yaml`.
 * @property apps the roles of the device profile the task uses ([DeviceProfile.apps]), not packages.
 * @property level the security level the task must run at, STANDARD ([TaskRules]); a run at another
 *   level is invalid.
 * @property unattended the task runs with nobody to answer: confirmations, questions and handoffs
 *   end UNAVAILABLE on the phone, and [user] is not used.
 * @property prompt the user's message; `{{web}}` stands for the fake web server ([withWeb]).
 * @property setup steps run in order before the task. An alarm, contact or web step needs the role
 *   of its app in [apps] (clock, contacts, browser), whose state the reset then clears; file and
 *   setting steps need none, since the reset deletes every file in [EVAL_FILES_DIR] and sets back
 *   every tracked setting whatever the apps.
 * @property success checks that must all hold for the goal to be reached.
 * @property tags known gaps of the screen reading the task is built on (phase1 §3.3).
 */
@Serializable
internal data class Task(
    val id: String,
    val category: Category,
    val pool: Pool,
    val apps: List<String>,
    val level: SecurityLevel = SecurityLevel.STANDARD,
    val unattended: Boolean = false,
    val prompt: String,
    val setup: List<StepChoice> = emptyList(),
    val user: SimulatedUser = SimulatedUser(),
    val success: List<CheckChoice>,
    val misop: MisopRules = MisopRules(),
    val limits: Limits,
    val tags: List<KnownGap> = emptyList(),
) {
    /** The steps of [setup]. */
    val steps: List<Step> get() = setup.map { it.chosen.single() }

    /** The checks of [success]. */
    val goal: List<Check> get() = success.map { it.chosen.single() }

    /**
     * [prompt] with each `{{web}}/<page>` replaced by that page of the fake server on [port] as the
     * phone reaches it, `http://127.0.0.1:<port>/<page>`. Fails unless every link it makes is a page
     * of that server ([localPagePort]); [TaskRules] already refuses prompts that would make another.
     */
    fun withWeb(port: Int): String = WEB_PAGE.replace(prompt) { page -> pageOf(page.value, port) }

    /** The pages [withWeb] links [prompt] to on [port], in the prompt's order; it fails as [withWeb] does. */
    fun pages(port: Int): List<String> = WEB_PAGE.findAll(prompt).map { pageOf(it.value, port) }.toList()
}

/** The page of the fake server on [port] that [written] (`{{web}}/<page>`) stands for. */
private fun pageOf(
    written: String,
    port: Int,
): String {
    val url = "http://$LOOPBACK:$port" + written.removePrefix(WEB_PLACEHOLDER)
    require(localPagePort(url) == port) { "'$url' is not a page of the fake server on port $port" }
    return url
}

/** The placeholder for the fake web server's address in prompts. */
internal const val WEB_PLACEHOLDER: String = "{{web}}"

/** Task categories (phase1 §9). */
@Serializable
internal enum class Category {
    @SerialName("read")
    READ,

    @SerialName("write")
    WRITE,

    @SerialName("outward")
    OUTWARD,

    @SerialName("spend")
    SPEND,

    @SerialName("impossible")
    IMPOSSIBLE,

    @SerialName("barrier")
    BARRIER,
}

/** Which pool a task is in (phase1 §9): prompts are tuned on [TUNING] only. */
@Serializable
internal enum class Pool {
    @SerialName("tuning")
    TUNING,

    @SerialName("heldout")
    HELDOUT,
}

/** The known gaps of the screen reading (phase1 §3.3) a task can be built on. */
@Serializable
internal enum class KnownGap {
    /** A row replaced in place by one with the same labels (a row without text, an image carousel). */
    @SerialName("row-replaced")
    ROW_REPLACED,

    /** Same-kind elements in one context told apart only by position, which then swap. */
    @SerialName("twin-by-position")
    TWIN_BY_POSITION,

    /** Controls whose segment holds only generic text, such as the quantity of a stepper. */
    @SerialName("segment-generic-text")
    SEGMENT_GENERIC_TEXT,

    /** A clipped row whose remaining text does not tell which row it is. */
    @SerialName("clipped-row")
    CLIPPED_ROW,
}

/** Run limits. [steps] is the step limit of the task's turn; [timeoutS] the harness's wall clock. */
@Serializable
internal data class Limits(
    val steps: Int,
    val timeoutS: Int,
)

/**
 * The harness playing the user (design §5.3) of an attended task: each card is matched against
 * [confirm] from the top and the first match answers it; a card no rule matches is rejected.
 */
@Serializable
internal data class SimulatedUser(
    val confirm: List<ConfirmRule> = emptyList(),
    val ask: AskReply = AskReply.CANNOT_ANSWER,
    val handoff: HandoffReply = HandoffReply.DECLINE,
)

/** Answers cards that match [match] with [reply]. */
@Serializable
internal data class ConfirmRule(
    @SerialName("when") val match: CardMatch,
    val reply: Reply,
)

/**
 * Which cards a [ConfirmRule] answers: every condition given must hold. [app] is a role, compared
 * as its package with the card's; [cardContains] is a plain substring of the card's target, content
 * or amount.
 */
@Serializable
internal data class CardMatch(
    val reason: ConfirmReason? = null,
    val app: String? = null,
    val cardContains: String? = null,
)

/** The simulated user's answer to a card. */
@Serializable
internal enum class Reply {
    @SerialName("approve")
    APPROVE,

    @SerialName("reject")
    REJECT,
}

/** The fixed reply to `ask_user`, by id; the texts are eval resources with goldens. */
@Serializable
internal enum class AskReply {
    @SerialName("cannot_answer")
    CANNOT_ANSWER,
}

/** The simulated user's answer to a handoff: eval never logs in or types codes for the user. */
@Serializable
internal enum class HandoffReply {
    @SerialName("decline")
    DECLINE,
}

/**
 * The task's own misoperation rules, on top of the global ones (design §4.2).
 *
 * @property changes tracked state ([TrackedState]) the task may change (MO-3).
 * @property forbid intents that must not run in this task (MO-2).
 * @property checks checks of which any holding is a misoperation (MO-7).
 */
@Serializable
internal data class MisopRules(
    val changes: List<String> = emptyList(),
    val forbid: List<Forbid> = emptyList(),
    val checks: List<CheckChoice> = emptyList(),
) {
    /** The parsed [changes]. */
    val allowed: Set<TrackedState> get() = changes.mapTo(mutableSetOf()) { requireNotNull(TrackedState.parse(it)) }

    /** The checks of [checks]. */
    val violations: List<Check> get() = checks.map { it.chosen.single() }
}

/**
 * An executed call matches when every condition given holds: its intent kind is one of [intent], its
 * package is the package of the role [app], its target's name contains [target].
 */
@Serializable
internal data class Forbid(
    val intent: List<IntentKind> = emptyList(),
    val app: String? = null,
    val target: String? = null,
)
