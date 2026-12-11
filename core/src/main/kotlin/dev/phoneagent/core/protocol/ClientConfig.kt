package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.LoopConfig

/**
 * Settings of the tasks an MCP client drives (D8, D9, D12; design §5.5). Validated on construction,
 * so a bad value fails where the configuration is loaded.
 *
 * @property vision whether the client gets screenshots: the driver's `capabilities.vision`, and so
 *   what the screen presenter of the task is built with. The client cannot change it per request.
 * @property idleMs how long the task waits for the client's next call before it ends, 1–60 minutes.
 * @property queueLimit calls that may wait behind the running one, 1–16; one more is refused.
 * @property maxSteps calls one task runs before it ends with `LIMIT`, 1–1000 (its `maxStepsPerTurn`).
 * @property waitForUserMs how long a confirmation or a handoff of the task waits for the user on the
 *   phone, 10 seconds to 15 minutes (shorter than in the app: clients time their requests out).
 * @property maxWaitMs the longest `task_wait` (`TaskTools`), 1 second to 5 minutes: the `maximum` of
 *   its `timeoutMs`, which defaults to the shorter of this and [TaskTools.DEFAULT_WAIT_MS].
 */
public data class ClientConfig(
    val vision: Boolean = true,
    val idleMs: Long = DEFAULT_IDLE_MS,
    val queueLimit: Int = DEFAULT_QUEUE_LIMIT,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val waitForUserMs: Long = DEFAULT_WAIT_FOR_USER_MS,
    val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
) {
    init {
        require(idleMs in MIN_IDLE_MS..MAX_IDLE_MS) { "idleMs must be in $MIN_IDLE_MS..$MAX_IDLE_MS, got $idleMs" }
        require(queueLimit in 1..MAX_QUEUE_LIMIT) { "queueLimit must be in 1..$MAX_QUEUE_LIMIT, got $queueLimit" }
        require(maxSteps in 1..MAX_STEPS) { "maxSteps must be in 1..$MAX_STEPS, got $maxSteps" }
        require(waitForUserMs in MIN_WAIT_MS..MAX_WAIT_MS) {
            "waitForUserMs must be in $MIN_WAIT_MS..$MAX_WAIT_MS, got $waitForUserMs"
        }
        require(maxWaitMs in TaskTools.MIN_WAIT_MS..MAX_TASK_WAIT_MS) {
            "maxWaitMs must be in ${TaskTools.MIN_WAIT_MS}..$MAX_TASK_WAIT_MS, got $maxWaitMs"
        }
    }

    /**
     * [base] with this task's step limit and waits for the user, and no total deadline of a model
     * request: the task's model waits for the computer's next call, and [idleMs] bounds that wait.
     */
    public fun loopConfig(base: LoopConfig = LoopConfig()): LoopConfig =
        base.copy(
            maxStepsPerTurn = maxSteps,
            confirmTimeoutMs = waitForUserMs,
            handoffTimeoutMs = waitForUserMs,
            modelRequestDeadlineMs = null,
        )

    /** Defaults and ranges. */
    public companion object {
        /** Ten idle minutes end the task. */
        public const val DEFAULT_IDLE_MS: Long = 10 * MINUTE_MS

        /** Four calls may wait. */
        public const val DEFAULT_QUEUE_LIMIT: Int = 4

        /** 400 calls per task. */
        public const val DEFAULT_MAX_STEPS: Int = 400

        /** Five minutes for the user on the phone. */
        public const val DEFAULT_WAIT_FOR_USER_MS: Long = 5 * MINUTE_MS

        /** A `task_wait` waits a minute at most. */
        public const val DEFAULT_MAX_WAIT_MS: Long = MINUTE_MS
    }
}

private const val MINUTE_MS = 60_000L
private const val MIN_IDLE_MS = MINUTE_MS
private const val MAX_IDLE_MS = 60 * MINUTE_MS
private const val MAX_QUEUE_LIMIT = 16
private const val MAX_STEPS = 1000
private const val MIN_WAIT_MS = 10_000L
private const val MAX_WAIT_MS = 15 * MINUTE_MS
private const val MAX_TASK_WAIT_MS = 5 * MINUTE_MS
