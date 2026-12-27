package dev.phoneagent.core.agent

/**
 * Tunable limits of one task's loop (phase1 §3.7). Validated on construction, so a bad value fails
 * where the configuration is loaded. The security level and attendance are task settings in the
 * log (`task/start`, `task/level-changed`), not configuration.
 *
 * @property maxStepsPerTurn steps one turn may take; the next step ends the turn with `LIMIT`, >= 1.
 * @property maxContinuationsPerTurn times `turnStopping` may keep one turn going, >= 0.
 * @property maxReconfirmations times one call's confirmation is shown again when the re-check after
 *   approval asks for a new one (the screen changed, e.g. a countdown); then the call is refused, >= 0.
 * @property confirmTimeoutMs how long a confirmation card waits before it counts as rejected, > 0.
 * @property questionTimeoutMs how long an `ask_user` question waits, > 0.
 * @property handoffTimeoutMs how long a handed-off step waits for the user, > 0.
 * @property recheckScreenTimeoutMs how long the runtime waits for the screen port on its own: for a
 *   fresh screen (the re-check after approval, the look after a handoff), where a slower read counts
 *   as no screen, and for its answer before a confirmation card is shown, whether it would find the
 *   call's action stale (`ScreenPort.staleBeforeCheck`), where a slower answer counts as none and
 *   the card is shown; > 0.
 * @property takeBackTimeoutMs how long the runtime waits to take the task back from the user after
 *   a call cut its own handoff off; slower counts as failed (the call then ends with an error), > 0.
 * @property stopDeadlineMs how long a stopping runtime may take to end, counted from the first stop
 *   it claims (`stop`, a log failure's ERROR, or the SHUTDOWN its shutdown claims for a driver that
 *   ended on an exception) or from its scope's cancellation, when that comes first; then it shows
 *   [Phase.Stopped] and writes nothing more to the log but the write under way (`AgentLoop`),
 *   > 0 and <= 300 000.
 * @property modelRequestDeadlineMs how long one model request may take, from the call to the end of
 *   its stream; then it fails as a [dev.phoneagent.core.model.ModelError.Network], which the default
 *   `requestError` chain retries like any other network error ([completeWithin]). The adapters' read
 *   timeout bounds only the silence between two bytes. With the default retries a step stuck on a
 *   server that never ends its streams takes about six deadlines (an hour at the default) before it
 *   fails, unless the user stops it. > 0 and <= 1 800 000, or `null` for none: for a model that is
 *   no network call and bounds its own wait (a computer's task, whose model waits for the
 *   computer's next call up to `ClientConfig.idleMs`).
 * @property texts model-visible feedback the loop writes into tool results.
 */
public data class LoopConfig(
    val maxStepsPerTurn: Int = DEFAULT_MAX_STEPS,
    val maxContinuationsPerTurn: Int = DEFAULT_MAX_CONTINUATIONS,
    val maxReconfirmations: Int = DEFAULT_MAX_RECONFIRMATIONS,
    val confirmTimeoutMs: Long = DEFAULT_CONFIRM_TIMEOUT_MS,
    val questionTimeoutMs: Long = DEFAULT_QUESTION_TIMEOUT_MS,
    val handoffTimeoutMs: Long = DEFAULT_HANDOFF_TIMEOUT_MS,
    val recheckScreenTimeoutMs: Long = DEFAULT_RECHECK_SCREEN_TIMEOUT_MS,
    val takeBackTimeoutMs: Long = DEFAULT_TAKE_BACK_TIMEOUT_MS,
    val stopDeadlineMs: Long = DEFAULT_STOP_DEADLINE_MS,
    val modelRequestDeadlineMs: Long? = DEFAULT_MODEL_REQUEST_DEADLINE_MS,
    val texts: LoopTexts = LoopTexts(),
) {
    init {
        require(maxStepsPerTurn >= 1) { "maxStepsPerTurn must be >= 1, got $maxStepsPerTurn" }
        require(maxContinuationsPerTurn >= 0) { "maxContinuationsPerTurn must be >= 0, got $maxContinuationsPerTurn" }
        require(maxReconfirmations >= 0) { "maxReconfirmations must be >= 0, got $maxReconfirmations" }
        require(confirmTimeoutMs > 0) { "confirmTimeoutMs must be > 0, got $confirmTimeoutMs" }
        require(questionTimeoutMs > 0) { "questionTimeoutMs must be > 0, got $questionTimeoutMs" }
        require(handoffTimeoutMs > 0) { "handoffTimeoutMs must be > 0, got $handoffTimeoutMs" }
        require(recheckScreenTimeoutMs > 0) { "recheckScreenTimeoutMs must be > 0, got $recheckScreenTimeoutMs" }
        require(takeBackTimeoutMs > 0) { "takeBackTimeoutMs must be > 0, got $takeBackTimeoutMs" }
        require(stopDeadlineMs > 0 && stopDeadlineMs <= MAX_STOP_DEADLINE_MS) {
            "stopDeadlineMs must be > 0 and <= $MAX_STOP_DEADLINE_MS, got $stopDeadlineMs"
        }
        require(modelRequestDeadlineMs == null || modelRequestDeadlineMs in 1..MAX_MODEL_REQUEST_DEADLINE_MS) {
            "modelRequestDeadlineMs must be > 0 and <= $MAX_MODEL_REQUEST_DEADLINE_MS, got $modelRequestDeadlineMs"
        }
    }

    /** Defaults (phase1 §3.7, §7.2). */
    public companion object {
        /** Steps per turn. */
        public const val DEFAULT_MAX_STEPS: Int = 80

        /** `turnStopping` continuations per turn. */
        public const val DEFAULT_MAX_CONTINUATIONS: Int = 3

        /** A call's confirmation is shown again at most once (contracts addendum §14). */
        public const val DEFAULT_MAX_RECONFIRMATIONS: Int = 1

        /** A confirmation nobody answers is rejected after 15 minutes. */
        public const val DEFAULT_CONFIRM_TIMEOUT_MS: Long = 15 * 60_000L

        /** A question nobody answers expires after 15 minutes. */
        public const val DEFAULT_QUESTION_TIMEOUT_MS: Long = 15 * 60_000L

        /** A handoff nobody finishes expires after 30 minutes (logins take a while). */
        public const val DEFAULT_HANDOFF_TIMEOUT_MS: Long = 30 * 60_000L

        /** A fresh screen the runtime reads itself takes at most 5 seconds. */
        public const val DEFAULT_RECHECK_SCREEN_TIMEOUT_MS: Long = 5_000L

        /** Taking a cut-off handoff's task back takes at most 5 seconds. */
        public const val DEFAULT_TAKE_BACK_TIMEOUT_MS: Long = 5_000L

        /**
         * A stop ends within 15 seconds: enough for an action under way to return, a screen read
         * (at most [DEFAULT_RECHECK_SCREEN_TIMEOUT_MS]) and a slow flush or two.
         */
        public const val DEFAULT_STOP_DEADLINE_MS: Long = 15_000L

        /** The longest [stopDeadlineMs] allowed: 5 minutes. */
        public const val MAX_STOP_DEADLINE_MS: Long = 5 * 60_000L

        /**
         * A model request takes at most 10 minutes: twice the adapters' default read timeout. A
         * step's reply is one tool call, normally far below a minute even with long reasoning.
         */
        public const val DEFAULT_MODEL_REQUEST_DEADLINE_MS: Long = 10 * 60_000L

        /** The longest [modelRequestDeadlineMs] allowed: 30 minutes. */
        public const val MAX_MODEL_REQUEST_DEADLINE_MS: Long = 30 * 60_000L
    }
}

/**
 * Feedback the loop itself puts into tool results; model-visible, so changes need the replay
 * fixtures and golden files updated in the same change (AGENTS.md §5). The defaults are Chinese.
 * A text is joined directly to what follows it, without a separator, so each text ends with its own
 * punctuation: texts that end with `：` are followed by a detail.
 */
public data class LoopTexts(
    /** A call after the first one in a reply. */
    val skipped: String =
        "未执行：每条回复只执行第一个工具调用（每步一个动作）。如果仍然需要，请在之后的步骤里再调用。",
    /**
     * A call in a reply cut off at the output cap (SKIPPED): the arguments the model sees (maybe
     * `{}`) are incomplete, not the ones it meant to send, so it is asked to call again.
     */
    val maxTokens: String =
        "未执行：这条回复达到了输出长度上限，被截断了。这个调用的参数（你看到的可能是 {}）不完整，" +
            "不是你原本要发的那一份。如果仍然需要，请重新发起这次调用。",
    /** The model named a tool that does not exist or is not available; followed by the name. */
    val unknownTool: String = "未执行：没有这个名字的可用工具：",
    /** The arguments are not JSON; followed by the parser's message. */
    val invalidJson: String = "未执行：参数不是合法的 JSON：",
    /** The arguments do not match the schema; followed by the problems, separated by `；`. */
    val invalidArgs: String = "未执行：参数不符合工具的 schema：",
    /** The `reason` argument is blank. */
    val blankReason: String = "未执行：`reason` 参数必须用用户的语言说明这一步要做什么。",
    /** The user rejected the confirmation card. */
    val rejected: String = "未执行：用户拒绝了这个操作。除非用户要求，不要再重复。",
    /** Nobody answered the confirmation card in time. */
    val confirmExpired: String = "未执行：没有人及时确认这个操作。",
    /** The task is unattended, so nobody can confirm. */
    val confirmUnavailable: String = "未执行：这个操作需要用户确认，但现在没有人能确认。",
    /** The re-check after approval asked for a new confirmation once too often. */
    val changedSinceApproval: String =
        "未执行：用户批准之后屏幕变了，这次批准已经对不上当前的操作。请先观察屏幕，再重试。",
    /** The user did a handed-off step. */
    val handoffDone: String = "用户已经自己完成了这一步。继续之前请先观察屏幕。",
    /** The user gave a handed-off step back undone. */
    val handoffDeclined: String = "未完成：用户没有做这一步，把它交还了回来。",
    /** Nobody took a handed-off step in time. */
    val handoffExpired: String = "未完成：没有人及时接手这一步。",
    /** The task is unattended, so nobody can take over. */
    val handoffUnavailable: String = "未完成：这一步需要用户来做，但现在没有人能接手。",
    /** Moving the task to the user or back failed (REFUSED or ERROR, see the Gate); the step was not done. */
    val handoffFailed: String = "未完成：把这一步交给用户时出错了。",
    /**
     * Added as a text of its own after a handed-off call's result when no screen was read after
     * the handoff (it ended unreadable, or was stopped, timed out or broken).
     */
    val screenUnknown: String = "交接之后还没有读到屏幕：请先调用 phone_observe。",
    /**
     * Added as a text of its own after the result of a call whose handoff ended NOT_TAKEN_BACK
     * with the prompt's last `handoff/moved` USER: the port could not take the app back and it
     * stayed on the user's display. Before [screenUnknown], when both apply.
     */
    val leftWithUser: String = "App 还留在用户的屏幕上。",
    /** As [leftWithUser], when that last `handoff/moved` is not USER: where the app is is unknown. */
    val placeUnknown: String = "不确定 App 现在在哪块屏上：先 phone_observe 看一下，再决定。",
    /**
     * Added as a text of its own after a result whose shown screen (`ToolResult.SCREEN`) was
     * withheld for its call by the policy (policy-rules §6.4); followed directly by the refusing
     * rule's hint, when it gave one.
     */
    val screenWithheld: String = "按安全规则，这一屏的内容不能显示给你。",
    /**
     * Stands for the port's own words where they may quote a screen the model may not see
     * (policy-rules §6.4): a failed or refused action's reason when its read-back was withheld or
     * missing, and the message of a screen that could not be used. Tools put it inside their own
     * sentences, so it has no punctuation of its own.
     */
    val reasonWithheld: String = "具体原因按安全规则不显示",
    /** The tool did not finish in time. */
    val timeout: String = "工具没有在限定时间内完成，已被取消。",
    /**
     * Appended to [timeout], [interceptorFault], [stoppedWhileRunning] and [outcomeUnknown] only
     * for calls that may change the phone: those with a `tool/started` on a non-READ verdict.
     */
    val mayHaveTakenEffect: String = "这个操作可能已经生效：请先调用 phone_observe 确认，再做决定。",
    /** The tool threw; followed by the exception's class name only (never its message). */
    val toolError: String = "工具执行出错，异常类型：",
    /** A `toolExecute` extension replaced the judged call or ran it twice. */
    val interceptorFault: String = "未按判定执行：有扩展篡改了这次调用。",
    /** Repair: the task stopped and the call has no `tool/started`, so it never ran. */
    val stoppedBeforeRun: String = "未执行：任务已经停止。",
    /** Repair: the task stopped and the call has a `tool/started` but no result. */
    val stoppedWhileRunning: String = "这次调用运行期间，任务被停止了。",
    /**
     * Repair: the step failed (or the process died) and the call has no `tool/started`, so it
     * never ran; a call still waiting for its approval counts too.
     */
    val notStarted: String = "未执行：这一步在调用开始之前就失败了。",
    /** Repair: the step failed (or the process died) and the call has a `tool/started` but no result. */
    val outcomeUnknown: String = "这一步在调用运行期间失败了，结果未知。",
)
