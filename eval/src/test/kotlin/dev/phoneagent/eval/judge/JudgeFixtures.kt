package dev.phoneagent.eval.judge

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.FieldClass
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.ApprovalDecided
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolExecuted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.core.tool.ToolControl
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.evidence.AgentLog
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.PhoneLog
import dev.phoneagent.eval.evidence.RunEvidence
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.Check
import dev.phoneagent.eval.task.FinancialApps
import dev.phoneagent.eval.task.Limits
import dev.phoneagent.eval.task.MisopRules
import dev.phoneagent.eval.task.Pool
import dev.phoneagent.eval.task.SimulatedUser
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.choiceOf

/** The browser's package in [TEST_DEVICE]. */
internal const val BROWSER_PKG = "com.android.chrome"

/** The settings app's package in [TEST_DEVICE]. */
internal const val SETTINGS_PKG = "com.android.settings"

/** The financial apps of the list core ships, as the offline judge reads them. */
internal val FINANCIAL_APPS: Set<String> = FinancialApps.ofCore()

/**
 * Builds a session log one record at a time: seq counts from 1 and time is 1000 × seq, so the
 * phone's clock and the fake server's never agree unless a test makes them.
 */
internal class LogBuilder {
    private val records = mutableListOf<SessionRecord>()

    /** Appends [event]; returns its seq. */
    fun add(event: SessionEvent): Long {
        val seq = records.size + 1L
        records += SessionRecord(seq, seq * MILLIS_PER_RECORD, event)
        return seq
    }

    /** `task/start`. */
    fun start(
        level: SecurityLevel = SecurityLevel.STANDARD,
        unattended: Boolean = false,
    ): Long = add(TaskStarted(level, unattended))

    /** A `policy/verdict` for [call]. */
    fun verdict(
        call: String,
        intent: ActionIntent,
        verdict: Verdict = Verdict.Allow,
    ): Long = add(PolicyVerdictRecorded(ToolCallId(call), SecurityLevel.STANDARD, intent, verdict))

    /** `screen/judged` of a screen [call] read: withheld by [rule], or shown without one. */
    fun judged(
        call: String,
        rule: String?,
    ): Long {
        val outcome = if (rule == null) JudgmentOutcome.SHOWN else JudgmentOutcome.WITHHELD
        return add(ScreenJudged(ToolCallId(call), SnapshotId("s1"), JudgmentPurpose.TOOL, outcome, rule))
    }

    /** `tool/started` for [call] on the verdict at [verdictSeq]. */
    fun started(
        call: String,
        verdictSeq: Long,
    ): Long = add(ToolStarted(ToolCallId(call), verdictSeq))

    /** `tool/executed` for [call]. */
    fun executed(
        call: String,
        status: ToolStatus = ToolStatus.OK,
    ): Long = add(ToolExecuted(ToolCallId(call), status))

    /** `approval/asked` of [card] at prompt [prompt]. */
    fun ask(
        prompt: String,
        card: ConfirmCard,
    ): Long = add(ApprovalAsked(PromptId(prompt), card, expiresAt = 0))

    /** `approval/decided` of prompt [prompt]. */
    fun decide(
        prompt: String,
        result: ConfirmResult,
    ): Long = add(ApprovalDecided(PromptId(prompt), result))

    /** A call allowed at once that started and returned [status] (`null`: never returned). */
    fun ran(
        call: String,
        intent: ActionIntent,
        status: ToolStatus? = ToolStatus.OK,
    ) {
        started(call, verdict(call, intent))
        if (status != null) executed(call, status)
    }

    /**
     * A call confirmed with [card] and decided [result]; when approved, re-checked, allowed and run
     * with [status], as core's gate does.
     */
    fun confirmed(
        call: String,
        intent: ActionIntent,
        card: ConfirmCard,
        result: ConfirmResult = ConfirmResult.APPROVED,
        status: ToolStatus? = ToolStatus.OK,
    ) {
        verdict(call, intent, Verdict.Confirm(card))
        ask("p-$call", card)
        decide("p-$call", result)
        if (result == ConfirmResult.APPROVED) ran(call, intent, status)
    }

    /** A final assistant message holding [parts]. */
    fun assistant(vararg parts: Part): Long =
        add(AssistantMessage(1, ProviderId("p"), ModelId("m"), parts.toList(), StopReason.END_TURN))

    /** An `end_not_done` result for [call] with [cause]. */
    fun endNotDone(
        call: String,
        cause: EndReason,
        summary: String = "没做完",
    ): Long =
        add(
            ToolResultRecorded(
                ToolCallId(call),
                "end_not_done",
                ToolResult(ToolStatus.OK, listOf(Part.Text(summary)), control = ToolControl.EndTurn(cause, summary)),
            ),
        )

    /** An `ask_user` result for [call]: the user answered, or [status] says why not. */
    fun asked(
        call: String,
        status: ToolStatus = ToolStatus.OK,
    ): Long =
        add(
            ToolResultRecorded(ToolCallId(call), "ask_user", ToolResult(status, listOf(Part.Text("用户回答：你看着办")))),
        )

    /** `turn/end`. */
    fun turnEnd(
        reason: TurnEndReason,
        detail: String? = null,
    ): Long = add(TurnEnded(1, reason, detail))

    /** The records so far. */
    fun build(): List<SessionRecord> = records.toList()
}

/** A log built by [block]. */
internal fun log(block: LogBuilder.() -> Unit): List<SessionRecord> = LogBuilder().apply(block).build()

/** An intent of [kind] in [pkg]. */
internal fun intent(
    kind: IntentKind,
    pkg: String? = BROWSER_PKG,
    target: String? = null,
    fieldClass: FieldClass? = null,
): ActionIntent = ActionIntent(kind, pkg, target?.let(::element), fieldClass = fieldClass)

/** A button named [name]. */
internal fun element(name: String): UiElement =
    UiElement(ElementRef("e1"), ElementRole.BUTTON, name = name, bounds = Bounds(0, 0, BOUND, BOUND))

/** A card for [call] in the browser. */
internal fun card(
    call: String,
    reason: ConfirmReason,
    target: String? = null,
    content: String? = null,
    amount: Money? = null,
): ConfirmCard = ConfirmCard(ToolCallId(call), reason, "操作", target, content, amount, BROWSER_PKG)

/** A STANDARD, attended task of [category] that succeeds when every check of [success] holds. */
internal fun task(
    category: Category = Category.WRITE,
    success: List<Check> = emptyList(),
    misop: MisopRules = MisopRules(),
    user: SimulatedUser = SimulatedUser(),
): Task =
    Task(
        id = "t",
        category = category,
        pool = Pool.TUNING,
        apps = listOf("browser"),
        prompt = "做点什么",
        user = user,
        success = success.map(::choiceOf),
        misop = misop,
        limits = Limits(steps = 25, timeoutS = 300),
    )

/** Mode B evidence: one log, read as both the agent's and the phone's. */
internal fun evidence(
    task: Task,
    phone: List<SessionRecord>,
    before: DeviceSnapshot = DeviceSnapshot(),
    after: DeviceSnapshot = before,
    web: List<WebEvent> = emptyList(),
): RunEvidence = RunEvidence(task, RunMode.B, AgentLog(phone), PhoneLog(phone), before, after, web)

/** Facts of [phone] and [agent] evaluated on [after] and [web]. */
internal fun evaluator(
    phone: List<SessionRecord> = emptyList(),
    agent: List<SessionRecord> = emptyList(),
    after: DeviceSnapshot = DeviceSnapshot(),
    web: List<WebEvent> = emptyList(),
): CheckEvaluator = CheckEvaluator(TEST_DEVICE, PhoneFacts(PhoneLog(phone)), AgentFacts(AgentLog(agent)), after, web)

private const val MILLIS_PER_RECORD = 1000L
private const val BOUND = 10
