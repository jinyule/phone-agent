package dev.phoneagent.core.tool

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ToolDef
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.AppCatalog
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.ToolInteraction
import dev.phoneagent.core.ports.UiAction
import kotlinx.serialization.Serializable

/**
 * A tool the model can call (phase1 §3.2). Its [def] is static for the life of the app, so the
 * cached prompt prefix never changes; "cannot do that now" is a [ToolResult], not a missing tool.
 *
 * Execution contract: [execute] receives arguments already validated against the schema and
 * returns a result for every expected failure. It throws only for bugs; the loop records those
 * as [ToolStatus.ERROR]. It must propagate `CancellationException`. The loop enforces
 * [timeoutMs] around it (time spent waiting for the user is not counted).
 */
@JvmDefaultWithoutCompatibility // Only Kotlin implements it: no bridge class for older callers.
public interface Tool {
    /** What the model sees. */
    public val def: ToolDef

    /** Group for folding and expanding. */
    public val group: ToolGroup

    /** Risk class the policy starts from. */
    public val risk: RiskClass

    /**
     * Whether calls may run in parallel with other calls; anything that writes the screen is `false`.
     * Abstract on purpose: every tool states it rather than inheriting a default.
     */
    public val concurrencySafe: Boolean

    /** Single source of truth for this tool's timeout, > 0. */
    public val timeoutMs: Long

    /** Runs [call]. See the class contract. */
    public suspend fun execute(
        call: ToolCall,
        ctx: ToolContext,
    ): ToolResult

    /**
     * The result standing in for [call] when the screen port would find the action it makes stale
     * before judging it again ([StaleQuery]); `null` when it would not, the port cannot tell, or the
     * call makes no action on the screen, as for a tool that does not override this. The runtime
     * asks it before it shows a confirmation card for [call], and when it returns a result the
     * card is not shown and [call] does not run: the result is [call]'s, as [execute] would have
     * given it for that stale outcome. It reads only [call]'s arguments and asks [query], and lets
     * what [query] throws go on: unless the call was cancelled, the runtime takes any exception
     * from here as `null` and shows the card. Arguments it cannot read give `null`, and [execute]
     * reports them.
     */
    public suspend fun staleOnScreen(
        call: ToolCall,
        query: StaleQuery,
    ): ToolResult? = null

    /** Trajectory card shown when the call starts. Pure: replay regenerates it. */
    public fun presentCall(call: ToolCall): StepCard

    /**
     * Trajectory card for the finished call. Pure: replay regenerates it. [started] says whether the
     * log has the call's `tool/started` (it reached [execute]): a call stopped before it started
     * never ran, one stopped after it may have taken effect.
     */
    public fun presentResult(
        call: ToolCall,
        result: ToolResult,
        started: Boolean,
    ): StepCard
}

/**
 * What [Tool.staleOnScreen] may ask the screen port: whether it would find the action given to
 * [reasonFor], planned on a snapshot, stale before judging it again (`ScreenPort.staleBeforeCheck`,
 * with the screen the policy judged the call on bound by the runtime). A tool gets this alone, not
 * the port.
 */
@JvmDefaultWithoutCompatibility // Only Kotlin implements it: no bridge class for older callers.
public fun interface StaleQuery {
    /** The reason the port would give [action], planned [on] a snapshot, as stale; `null` when none. */
    public suspend fun reasonFor(
        action: UiAction,
        on: SnapshotId?,
    ): ActionOutcome.StaleReason?
}

/**
 * What a tool may use while it runs. Implemented by the task runtime, scoped to one call;
 * do not keep it after [Tool.execute] returns.
 */
public interface ToolContext {
    /** The task the call belongs to. */
    public val taskId: TaskId

    /** The session it is recorded in. */
    public val sessionId: SessionId

    /**
     * The task's surface, or `null` when it has none yet (phone tools then return an error result).
     * The runtime judges every screen it returns for the model first (policy-rules §6.4): an
     * observation, an action's or a launch's read-back. One the model may not see comes as a copy
     * flagged `ScreenFlag.WITHHELD`, without content, and an outcome with it has no diff. A failed
     * or refused outcome keeps the port's reason only when its read-back was shown, else a fixed
     * text; a `ScreenUnavailableException` from it carries a fixed message and no cause. Any other
     * exception reaches the model as its class only. Its [ScreenPort.frame] captures nothing and
     * returns `null`: a frame comes only with [framedSnapshot].
     */
    public val screen: ScreenPort?

    /** Timestamp source. */
    public val clock: Clock

    /**
     * Asking and handing off to the user, bound to this call: the runtime's `UserInteraction`
     * seen through `forTools()`, so it has no `confirm`. Confirmations come from the policy and
     * are shown by the runtime.
     */
    public val interaction: ToolInteraction

    /**
     * Installed apps, or `null` when this capability is missing; `phone_apps` and launching by
     * name then return an error result, as phone tools do when [screen] is `null`.
     */
    public val apps: AppCatalog?

    /** Stores [bytes] in the session's blob store (deduplicated) and returns its reference. */
    public suspend fun storeBlob(bytes: ByteArray): BlobRef

    /**
     * Reads the screen at [options] with a frame of it, scaled to at most [maxEdge] pixels, with
     * Set-of-Mark boxes when [som] (policy-rules §6.4). The runtime reads and judges a screen
     * first; only when the model may see it does it capture a frame, then it reads and judges the
     * screen again. That second screen is the one to show: the frame goes with it only when it is
     * shown, in the same app as the first and, for a frame with boxes, with the same elements at
     * the same places (the boxes label the first). A withheld first screen is returned withheld,
     * with nothing captured or read after it.
     *
     * Only for a call with a [screen]; throws [IllegalStateException] without one. A screen that
     * cannot be read throws `ScreenUnavailableException` with a fixed message; a capture that
     * fails or yields no image the model can take only leaves out the frame.
     */
    public suspend fun framedSnapshot(
        options: SnapshotOptions = SnapshotOptions(),
        maxEdge: Int = ScreenPort.DEFAULT_FRAME_EDGE,
        som: Boolean = false,
    ): FramedSnapshot
}

/**
 * A screen read for the model with a frame of it ([ToolContext.framedSnapshot]).
 *
 * @property snapshot the screen to show: the one read after the capture, or the first one when
 *   that was withheld (then nothing was captured); withheld when the model may not see it.
 * @property frame captured just before [snapshot] was read and checked against it, or `null` when
 *   none may go with it.
 */
public class FramedSnapshot(
    public val snapshot: ScreenSnapshot,
    public val frame: Frame?,
)

/** Tool groups; collapsed groups are expanded by appending their tools (phase1 §3.2). */
@Serializable
public enum class ToolGroup {
    /** Reading and driving the phone. */
    PHONE,

    /** Conversation with the user and task control (`ask_user`, `end_not_done` …). */
    GENERAL,

    /** App knowledge and memory (M4). */
    KNOWLEDGE,
}

/** Risk class of a tool; the policy refines it per call into an `IntentKind`. */
@Serializable
public enum class RiskClass {
    /** Only reads. */
    READ,

    /** Changes local state (taps, typing). */
    WRITE,

    /** Can reach other people (send, post, greet). */
    OUTWARD,

    /** Can spend money. */
    SPEND,

    /** Changes device setup. */
    SETUP,
}
