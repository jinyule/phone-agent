package dev.phoneagent.core.tools

import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ScreenPresenter
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolContext
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `phone_wait(condition, text?, timeoutMs?)` (phase1 §5): waits until a text appears or
 * disappears, or until the screen is quiet for [stableQuietMs]. Ends with the page as it is then;
 * an unmet condition is an error result so the model notices. All waiting is coroutine time
 * (`delay`, `withTimeoutOrNull`), so it is cancellable and testable in virtual time.
 *
 * - **appear / disappear**: read, check, and if not yet, read again one [readIntervalMs] later,
 *   until the deadline. Reads, not change events, decide: [ScreenPort.awaitChange] only reports
 *   changes after it is called, so a change between a read and the call would be lost, while the
 *   next read always sees it; and a screen that changes every frame still costs one read per
 *   interval. At the deadline the last page is checked once more, so a condition that came true
 *   in the meantime is reported as met.
 *
 *   The wait between reads is not raced against [ScreenPort.awaitChange] ("whichever comes
 *   first"): the minimum read interval is also the longest wait, so a change event could never
 *   bring a read forward; racing would only add one port call per round, with the same result.
 * - **stable**: [ScreenPort.awaitChange] until a quiet period of [stableQuietMs], then a read;
 *   each look after a change takes at least [readIntervalMs], so a port that reports changes
 *   without suspending cannot spin the loop or hold off cancellation. A withheld read after a
 *   quiet period is waited past like a change: one [readIntervalMs] later, the wait for a quiet
 *   period starts over.
 *
 * The result is a text with the condition line, then the page in a text of its own, the screen
 * part (`ToolResult.SCREEN_PART`).
 *
 * A withheld screen ([ScreenFlag.WITHHELD], policy-rules §6.4) meets no condition: its text is not
 * there to check, which is neither "appeared" nor "gone", and it does not show that the screen
 * settled. The wait goes on past it, whatever the condition; when the last screen is withheld,
 * the result says the condition could not be checked, as an error. If the final page is visible
 * but stable timed out before a quiet period and a read interval (in which a quiet screen would
 * have settled) had passed since the screen was last known withheld (its latest withheld read, or
 * the first change after that read), the result names that interruption; once that time had
 * passed, the screen had the time to settle and did not, and the result says it kept changing, as
 * for a wait that met no withheld screen.
 *
 * A display with no window to read ([ScreenFlag.NO_WINDOW]) shows no text, which is not "gone":
 * disappear waits past it. When the last screen has no window and the condition is not met,
 * whichever it is, the result says it could not be checked, as an error, and points to the page
 * (a stable one that is not met does not say the screen kept changing: the reads may have taken
 * the time). Stable is judged as usual, and a met one says the display still has no window to
 * read and not to wait again.
 */
internal class PhoneWaitTool(
    private val presenter: ScreenPresenter,
    private val stableQuietMs: Long,
    private val readIntervalMs: Long,
    override val timeoutMs: Long,
) : PhaseOneTool(
        name = "phone_wait",
        description =
            "等屏幕满足条件再返回：condition=appear 等 text 出现，disappear 等 text 消失，stable 等画面不再变化（加载、动画）。" +
                "timeoutMs 最多 30000，默认 10000。返回等完之后的一屏。",
        mask = presenter::mask,
        declare = {
            string("condition", "等什么。", required = true, enum = CONDITIONS.keys.toList())
            string("text", "appear、disappear 时要等的文字（按包含匹配）。stable 时不填。")
            integer("timeoutMs", "最多等多久（毫秒）。默认 10000。", MIN_WAIT_MS..MAX_WAIT_MS)
        },
    ) {
    override val group: ToolGroup = ToolGroup.PHONE
    override val risk: RiskClass = RiskClass.READ
    override val concurrencySafe: Boolean = true

    override suspend fun execute(
        call: ToolCall,
        ctx: ToolContext,
    ): ToolResult {
        val args = reader(call)
        val condition = args.choice("condition", CONDITIONS, required = true)
        val text = args.string("text", max = MAX_TEXT)
        val timeout = args.integer("timeoutMs", MIN_WAIT_MS..MAX_WAIT_MS) ?: DEFAULT_WAIT_MS
        when {
            condition == Condition.STABLE && args.has("text") -> {
                args.problem("condition=stable 不用 `text`")
            }

            condition != null && condition != Condition.STABLE && !args.has("text") -> {
                args.problem("condition=${condition.wire} 需要 `text`")
            }
        }
        val plan = condition?.let { Wait(it, text?.let(::normalize), text, timeout) }
        return when (val parsed = args.finish(USAGE, plan)) {
            is Parsed.Invalid -> ToolResults.invalid(parsed.message)
            is Parsed.Ok -> run(ctx, parsed.value)
        }
    }

    private suspend fun run(
        ctx: ToolContext,
        wait: Wait,
    ): ToolResult {
        val screen = ctx.screen ?: return ToolResults.NO_SCREEN
        return when (val waited = screenCall { waitFor(screen, wait) }) {
            is ScreenCall.Unavailable -> ToolResults.unavailable(waited.error, presenter)
            is ScreenCall.Done -> report(wait, waited.value)
        }
    }

    private suspend fun waitFor(
        screen: ScreenPort,
        wait: Wait,
    ): WaitResult {
        val room = Room()
        val matched =
            withTimeoutOrNull(wait.timeoutMs) {
                if (wait.condition == Condition.STABLE) {
                    settled(screen, room).also { room.close() }
                } else {
                    untilTextMatches(screen, wait)
                }
            }
        if (matched != null) return WaitResult(matched, met = true, cutShort = false)
        val last = screen.snapshot()
        return WaitResult(last, wait.condition != Condition.STABLE && matches(last, wait), room.ranOut)
    }

    private suspend fun untilTextMatches(
        screen: ScreenPort,
        wait: Wait,
    ): ScreenSnapshot {
        var snapshot = screen.snapshot()
        while (!matches(snapshot, wait)) {
            delay(readIntervalMs)
            snapshot = screen.snapshot()
        }
        return snapshot
    }

    /**
     * The first screen read after a quiet period that is not withheld (see the class comment);
     * [room] is told of each withheld read and of each change.
     */
    private suspend fun CoroutineScope.settled(
        screen: ScreenPort,
        room: Room,
    ): ScreenSnapshot {
        var snapshot: ScreenSnapshot
        do {
            do {
                val changed = changedWithin(screen)
                if (changed) room.changed(this)
            } while (changed)
            snapshot = screen.snapshot()
            val hidden = withheld(snapshot)
            if (hidden) {
                room.withheld(this)
                delay(readIntervalMs)
            }
        } while (hidden)
        return snapshot
    }

    /**
     * Whether a stable wait had the time to settle since the screen was last known withheld: a
     * quiet period and a read interval, in which a quiet screen would have been read. Counted in
     * coroutine time from the latest withheld read, and anew from the first change after it (the
     * earliest the screen can have come back; nothing is read until a quiet period, so a change
     * of the withheld screen itself counts the same).
     */
    private inner class Room {
        private var timer: Job? = null
        private var hidden = false

        /** Whether the wait was cancelled (its deadline) before that time had passed; `false` with no withheld read. */
        val ranOut: Boolean get() = timer?.isCancelled == true

        fun withheld(scope: CoroutineScope) {
            hidden = true
            restart(scope)
        }

        fun changed(scope: CoroutineScope) {
            if (!hidden) return
            hidden = false
            restart(scope)
        }

        /** The wait settled: nothing is counted any more, so its scope does not wait for it. */
        fun close() {
            timer?.cancel()
        }

        private fun restart(scope: CoroutineScope) {
            timer?.cancel()
            timer = scope.launch { delay(stableQuietMs + readIntervalMs) }
        }
    }

    /** Whether the screen changed within [stableQuietMs]; after a change, returns no sooner than [readIntervalMs]. */
    private suspend fun changedWithin(screen: ScreenPort): Boolean =
        coroutineScope {
            val floor = launch { delay(readIntervalMs) }
            val changed = screen.awaitChange(stableQuietMs)
            if (changed) floor.join() else floor.cancel()
            changed
        }

    /**
     * Whether [snapshot] meets [wait]; a withheld one never does, and one with no window never
     * meets disappear: neither can be checked.
     */
    private fun matches(
        snapshot: ScreenSnapshot,
        wait: Wait,
    ): Boolean =
        when {
            withheld(snapshot) -> false
            wait.condition == Condition.APPEAR -> shows(snapshot, wait.needle)
            else -> !noWindow(snapshot) && !shows(snapshot, wait.needle)
        }

    private fun report(
        wait: Wait,
        result: WaitResult,
    ): ToolResult {
        val (snapshot, met, cutShort) = result
        val line =
            when {
                withheld(snapshot) -> UNCHECKED
                !noWindow(snapshot) -> conditionLine(wait, met, cutShort)
                !met -> "等了 ${seconds(wait.timeoutMs)} 秒，$NO_WINDOW_UNCHECKED"
                wait.condition == Condition.STABLE -> STABLE_NO_WINDOW
                else -> conditionLine(wait, met, cutShort)
            }
        val details =
            buildJsonObject {
                put("met", met)
                put(ToolResult.SCREEN, snapshot.id.value)
                putScreenPart(1, ScreenForm.PAGE)
            }
        val content = listOf(Part.Text(line), Part.Text(presenter.page(snapshot, SnapshotDetail.BRIEF)))
        return ToolResult(if (met) ToolStatus.OK else ToolStatus.ERROR, content, details)
    }

    private fun conditionLine(
        wait: Wait,
        met: Boolean,
        cutShort: Boolean,
    ): String {
        val shown = wait.text?.let { "「${presenter.mask(it)}」" }.orEmpty()
        val seconds = seconds(wait.timeoutMs)
        return when (wait.condition) {
            Condition.APPEAR -> {
                if (met) "等到了：${shown}出现了。" else "等了 $seconds 秒，${shown}还没有出现。"
            }

            Condition.DISAPPEAR -> {
                if (met) "等到了：${shown}消失了。" else "等了 $seconds 秒，${shown}还在。"
            }

            Condition.STABLE -> {
                when {
                    met -> "画面已经稳定。"
                    cutShort -> "等了 $seconds 秒，期间有画面不能显示，恢复显示后没来得及确认画面稳定。"
                    else -> "等了 $seconds 秒，画面一直在变。"
                }
            }
        }
    }

    /** [ms] as seconds with at most one decimal, e.g. `2`, `0.5`. */
    private fun seconds(ms: Long): String {
        val tenths = ms / TENTH_MS
        return if (tenths % DECIMAL == 0L) "${tenths / DECIMAL}" else "${tenths / DECIMAL}.${tenths % DECIMAL}"
    }

    private fun shows(
        snapshot: ScreenSnapshot,
        needle: String?,
    ): Boolean {
        val texts =
            snapshot.elements.flatMap { listOfNotNull(it.name, it.value, it.hint) } +
                snapshot.ocr.orEmpty().map { it.text }
        return needle != null && texts.any { normalize(it).contains(needle) }
    }

    private enum class Condition(
        val wire: String,
    ) {
        APPEAR("appear"),
        DISAPPEAR("disappear"),
        STABLE("stable"),
    }

    /** A validated wait; [needle] is [text] normalized for matching. */
    private data class Wait(
        val condition: Condition,
        val needle: String?,
        val text: String?,
        val timeoutMs: Long,
    )

    /** How a wait ended. [cutShort]: a stable wait's deadline came too soon after a withheld screen ([Room.ranOut]). */
    private data class WaitResult(
        val snapshot: ScreenSnapshot,
        val met: Boolean,
        val cutShort: Boolean,
    )

    companion object {
        /** Longest wait the schema allows (phase1 §5: `timeoutMs ≤ 30000`). */
        const val MAX_WAIT_MS: Long = 30_000
        private const val MIN_WAIT_MS = 500L
        private const val DEFAULT_WAIT_MS = 10_000L
        private const val TENTH_MS = 100L
        private const val DECIMAL = 10L
        private const val MAX_TEXT = 200
        private const val USAGE = "phone_wait(condition=appear/disappear/stable, text?, timeoutMs?)"
        private val CONDITIONS = Condition.entries.associateBy { it.wire }
        private const val UNCHECKED = "这一屏不能显示，条件无法核实。"
        private const val NO_WINDOW_UNCHECKED =
            "截止时这块屏没有可读的窗口，条件无法核实：按页面上的提示打开 App、请用户处理或者结束。"
        private const val STABLE_NO_WINDOW =
            "画面已经稳定，但这块屏还是没有可读的窗口：不用再等了，按页面上的提示打开 App、请用户处理或者结束。"
    }
}

/** [text] as it is matched: without whitespace, in lower case. */
private fun normalize(text: String): String = text.filterNot(Char::isWhitespace).lowercase()

/** Whether the runtime withheld [snapshot] (policy-rules §6.4). */
private fun withheld(snapshot: ScreenSnapshot): Boolean = ScreenFlag.WITHHELD in snapshot.flags

/** Whether [snapshot] is of a display with no window to read. */
private fun noWindow(snapshot: ScreenSnapshot): Boolean = ScreenFlag.NO_WINDOW in snapshot.flags
