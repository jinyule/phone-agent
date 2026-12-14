package dev.phoneagent.core.tools

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.LaunchRefusal
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ScreenPresenter
import dev.phoneagent.core.tool.ScreenText
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Model-facing results shared by the tools. Results carry state, not new tool descriptions
 * (phase1 §3.2): "cannot do that now" is explained here, with what to do next.
 *
 * Text that comes from the device (failure and refusal reasons, exception messages) goes through
 * [ScreenPresenter.mask] like screen text, since it may quote what is on screen.
 */
internal object ToolResults {
    /**
     * How a result says "end blocked": it names both required arguments of `end_not_done`, so the
     * call made as written is valid.
     */
    const val END_BLOCKED = "end_not_done（cause 用 blocked，summary 说明卡在哪、用户可以怎么办）"

    /** The task has no surface yet ([dev.phoneagent.core.tool.ToolContext.screen] is `null`). */
    val NO_SCREEN: ToolResult =
        ToolResult.failure(
            ToolStatus.ERROR,
            "现在没有可操作的屏幕（后台屏还没准备好），这一步没有执行。稍后再试；一直这样就 $END_BLOCKED。",
        )

    /** Arguments failed the boundary check; [message] lists the problems and the usage. */
    fun invalid(message: String): ToolResult = ToolResult.failure(ToolStatus.INVALID_ARGS, message)

    /** The surface threw [error]: it cannot be used at all right now; its message is masked by [presenter]. */
    fun unavailable(
        error: ScreenUnavailableException,
        presenter: ScreenPresenter,
    ): ToolResult =
        ToolResult.failure(
            ToolStatus.ERROR,
            "屏幕暂时用不了（${presenter.mask(error.message.orEmpty())}），这一步可能没有执行。过一会儿先 phone_observe，再决定下一步。",
        )

    /**
     * The result of an action or launch: a text with the status line ([done] says what was done,
     * e.g. "已点击 @e10"), then a text with the screen after it from [presenter], named in
     * `details` as the screen part (`ToolResult.SCREEN_PART`, with its form). [plannedOn] is the
     * snapshot the action named, or `null`.
     *
     * The status line follows the port's [ActionOutcome.effect], which compares the screen right
     * before and right after the action; the diff below it compares with the screen the model last
     * read. A `NO_CHANGE` with a diff that is not empty therefore says both: the action changed
     * nothing, and here is what differs from the last read, not necessarily caused by the action
     * (see `okLine`). A done action's line then says each of its [ActionOutcome.notes]; a failure
     * leaves them to its reason, which says the same in the port's words.
     *
     * Whenever the outcome has a screen after it, the text shows that screen (diff or page, for
     * every status, refusals included) and `details.screen` names it; without one the text tells
     * the model to observe and `details` has no `screen`. So `details.screen` is always a screen
     * the model has seen.
     *
     * A stale ref's text gives its [ActionOutcome.StaleReason.hint] (fixed text, not masked) and
     * says that nothing was done; `details.staleReason` names the reason. A tap at a point ([aimed],
     * [tapAt]) is stale when something else at that point would take it now, or the screen it was planned
     * on is forgotten: its text says so of the point, without the hint, which speaks of an
     * element. A touch that would land on the soft keyboard (KEYBOARD), or that cannot be told to
     * land on window content the check saw (COVERED: on the screen it was planned or judged on, or
     * on the read the action began with), at a point or at an element's center, gets a text of its
     * own saying how to go on, which does not claim a window covers the point now. An action judged
     * again on the read the port made for it and not allowed there (REJUDGED) gets a text of its own
     * too, the same at a point, at an element and for a swipe, which says nothing of the screen nor
     * of the verdict. A swipe from a
     * point ([aimed], [swipeFrom]) is stale when it may press where it starts and that would reach something else now,
     * when the screen it was judged on is forgotten, or when the display is no longer the size or
     * takes touches otherwise than when it was judged: its text names the swipe and its start, as
     * a swipe takes no ref, nor anything else. The latest screen, when there is one, follows as a
     * whole page in the screen part; without one the result is that text alone and has no screen
     * part.
     *
     * A launch refused for a known kind of reason ([ActionOutcome.Status.LaunchRefused]) is told
     * by its kind's [LaunchRefusal.hint] (fixed text, not masked), then what to do next, which
     * depends on what was [launched]: for a page an app keeps to itself, a link or a system intent
     * is told to open the app with phone_launch and go to the page from there, while an app (or a
     * launch not named, which no port gives) is told not to launch it again; `details.launchRefusal`
     * names the kind.
     */
    @Suppress("LongParameterList") // What was done and its outcome, then what it was aimed at or opened.
    fun outcome(
        done: String,
        outcome: ActionOutcome,
        plannedOn: SnapshotId?,
        presenter: ScreenPresenter,
        aimed: Aimed? = null,
        launched: LaunchTarget? = null,
    ): ToolResult {
        val (status, line) =
            when (val result = outcome.status) {
                ActionOutcome.Status.Ok -> {
                    ToolStatus.OK to okLine(done, outcome) + outcome.notes.sorted().joinToString("") { noteLine(it) }
                }

                is ActionOutcome.Status.Failed -> {
                    ToolStatus.ERROR to "没有做成：${presenter.mask(result.reason)}。看一下现在的画面再决定下一步。"
                }

                is ActionOutcome.Status.Refused -> {
                    ToolStatus.REFUSED to
                        "手机拒绝了这个动作：${presenter.mask(result.reason)}。不要重试同一个动作，换个办法，或者 end_not_done。"
                }

                ActionOutcome.Status.OwnApp -> {
                    ToolStatus.REFUSED to OWN_APP_LINE
                }

                is ActionOutcome.Status.LaunchRefused -> {
                    ToolStatus.REFUSED to launchRefusedLine(result.reason, launched)
                }

                is ActionOutcome.Status.StaleRef -> {
                    return stale(result.reason, outcome, presenter, aimed ?: REF_AIMED)
                }
            }
        return withScreen(status, line, presenter.afterAction(outcome, plannedOn), outcome)
    }

    /**
     * A stale ref, a tap at a point or a swipe from one that is stale ([aimed]): nothing was done;
     * the latest screen, when there is one, as a whole page.
     */
    private fun stale(
        reason: ActionOutcome.StaleReason,
        outcome: ActionOutcome,
        presenter: ScreenPresenter,
        aimed: Aimed,
    ): ToolResult {
        val where = aimed.where
        val stale =
            when {
                reason == ActionOutcome.StaleReason.KEYBOARD -> {
                    "键盘盖住了$where，${aimed.pressing}会按到键盘上的键，这一步没有执行。要输入文字请用 phone_type；" +
                        "要${aimed.verb}键盘下面的东西，先用 phone_key 按 back 收起键盘，再 phone_observe 读最新一屏。"
                }

                reason == ActionOutcome.StaleReason.COVERED -> {
                    "无法确认${where}会落在已核对的窗口内容上，这一步没有执行。返回和回主屏请用 phone_key。"
                }

                reason == ActionOutcome.StaleReason.REJUDGED -> {
                    "执行前重新读了一次屏，按现在这一屏重新判定，这一步和计划或批准时判的不一样了" +
                        "（可能要用户确认、要交给用户，或者不允许），所以没有执行，也没有问用户。"
                }

                aimed == REF_AIMED -> {
                    "编号过期了（${reason.hint}），这一步没有执行。"
                }

                reason == ActionOutcome.StaleReason.FORGOTTEN -> {
                    "计划或批准时的那一屏太旧了，核对不了${where}上的东西，这一步没有执行。"
                }

                else -> {
                    aimed.moved
                }
            }
        val keyboard = reason == ActionOutcome.StaleReason.KEYBOARD
        val onward = if (keyboard) "" else "先 phone_observe 读最新一屏，${aimed.next}。"
        val after =
            outcome.after
                ?: return ToolResult(ToolStatus.ERROR, listOf(Part.Text(stale + onward)), details(outcome))
        val page = ScreenText(presenter.page(after, SnapshotDetail.BRIEF), ScreenForm.PAGE)
        val below = if (keyboard) "下面是现在的一屏：" else "下面是最新一屏，请${aimed.byIt}："
        return withScreen(ToolStatus.ERROR, stale + below, page, outcome)
    }

    /** [line], then [screen] in a text of its own that `details` names as the screen part. */
    private fun withScreen(
        status: ToolStatus,
        line: String,
        screen: ScreenText,
        outcome: ActionOutcome,
    ): ToolResult =
        ToolResult(
            status,
            listOf(Part.Text(line), Part.Text(screen.text)),
            details(outcome) { putScreenPart(1, screen.form) },
        )

    /**
     * The status line of a done action. The port's NO_CHANGE compares the screen right before and
     * right after the action; the diff compares with the screen the model last read. When the
     * port saw no change but the diff is not empty, the line says both, so the model neither
     * takes the changes for the action's effect nor hears "no change" over a diff. When the port
     * saw no change and a window changed after that read without the display being read again
     * ([OutcomeNote.LATE_READ_UNFINISHED]), the line says only what was done: its note says the
     * rest, and "no change" may be wrong. Any other effect is said as ever, with the note after it.
     */
    private fun okLine(
        done: String,
        outcome: ActionOutcome,
    ): String =
        when {
            outcome.effect == ActionOutcome.Effect.NO_CHANGE && OutcomeNote.LATE_READ_UNFINISHED in outcome.notes -> {
                "$done。"
            }

            outcome.effect == ActionOutcome.Effect.NO_CHANGE && outcome.diff?.isEmpty == false -> {
                "$done，但动作前后画面没有变化：可能还在加载（可以 phone_wait），也可能这个动作在这里不起作用。" +
                    "和你上次看到的画面相比的变化见下面，不一定是这个动作造成的。"
            }

            else -> {
                effectLine(done, outcome.effect)
            }
        }

    /** What [note] adds to a done action's status line. */
    private fun noteLine(note: OutcomeNote): String =
        when (note) {
            OutcomeNote.NOT_RESTARTED -> {
                "这次没有确认它的进程已经重启，App 里原来的状态可能还在。"
            }

            OutcomeNote.LATE_READ_UNFINISHED -> {
                "之后有窗口出现或变化，但没来得及重新读屏，下面是刚做完时读到的画面，可能已经过时：" +
                    "先 phone_wait 等一下或者 phone_observe 重新看屏，再决定下一步，不要直接重复这一步。"
            }
        }

    private fun effectLine(
        done: String,
        effect: ActionOutcome.Effect,
    ): String =
        when (effect) {
            ActionOutcome.Effect.CHANGED -> {
                "$done。"
            }

            ActionOutcome.Effect.NO_CHANGE -> {
                "$done，但画面没有变化：可能还在加载（可以 phone_wait），也可能这个动作在这里不起作用，换个目标或办法。"
            }

            ActionOutcome.Effect.NEW_APP -> {
                "$done，前台换成了另一个 App。"
            }

            ActionOutcome.Effect.SPILLED_BACK -> {
                "$done。App 曾跳到用户正在用的主屏，已经挪回后台屏。"
            }

            ActionOutcome.Effect.OPENED_FOR_USER -> {
                "$done，但页面开在了用户正在用的主屏 App 里（没有挪动，以免打扰用户）。不要重复这个动作；需要的话 ask_user。"
            }

            ActionOutcome.Effect.RATE_LIMITED -> {
                "$done，但 App 提示操作太频繁。先停一停，不要重复同样的动作；还不行就 $END_BLOCKED。"
            }

            ActionOutcome.Effect.SECURE_PAGE -> {
                "$done，新页面禁止截屏。需要用户在这一页操作时，用 hand_to_user(kind=secure_page)。"
            }

            ActionOutcome.Effect.UNKNOWN -> {
                "$done，但不确定有没有效果。"
            }
        }

    private fun details(
        outcome: ActionOutcome,
        more: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject =
        buildJsonObject {
            put(
                "outcome",
                when (outcome.status) {
                    ActionOutcome.Status.Ok -> "ok"
                    is ActionOutcome.Status.Failed -> "failed"
                    is ActionOutcome.Status.Refused -> "refused"
                    ActionOutcome.Status.OwnApp -> "own_app"
                    is ActionOutcome.Status.StaleRef -> "stale_ref"
                    is ActionOutcome.Status.LaunchRefused -> "launch_refused"
                },
            )
            (outcome.status as? ActionOutcome.Status.StaleRef)?.let { put("staleReason", it.reason.name) }
            (outcome.status as? ActionOutcome.Status.LaunchRefused)?.let { put("launchRefusal", it.reason.name) }
            put("effect", outcome.effect.name)
            outcome.after?.let { put(ToolResult.SCREEN, it.id.value) }
            more()
        }
}

/** Result of calling the screen port: its value, or the surface was unusable. */
internal sealed interface ScreenCall<out T> {
    /** The port returned [value]. */
    data class Done<T>(
        val value: T,
    ) : ScreenCall<T>

    /** The port threw [error]. */
    data class Unavailable(
        val error: ScreenUnavailableException,
    ) : ScreenCall<Nothing>
}

/** Runs one screen-port call; an unusable surface becomes [ScreenCall.Unavailable]. Cancellation propagates. */
internal suspend fun <T> screenCall(call: suspend () -> T): ScreenCall<T> =
    try {
        ScreenCall.Done(call())
    } catch (unavailable: ScreenUnavailableException) {
        // Expected: the display or accessibility service went away; the caller tells the model.
        ScreenCall.Unavailable(unavailable)
    }

/**
 * What an action that went stale was aimed at, as its result names it and says what to do next:
 * [where] the touch would go down, [pressing] it, the [verb] for doing it, the text when something
 * else is there now ([moved]), and what to use next, after observing ([next]) or with the screen
 * shown ([byIt]). A ref ([ToolResults.outcome] without one), a tap at a point ([tapAt]) or a swipe
 * from one ([swipeFrom]).
 */
internal class Aimed(
    val where: String,
    val pressing: String,
    val verb: String,
    val moved: String,
    val next: String,
    val byIt: String,
)

/**
 * What the model is told when the port refused an action on this app's own UI. It quotes nothing
 * of the screen; its guidance is the policy's for the own app (`hard.own_app`), word for word.
 */
internal const val OWN_APP_LINE: String =
    "手机拒绝了这个动作：它会作用在本 App 自己的界面上。" +
        "智能体不能操作自己的 App。请用 phone_launch 打开别的 App，在那里继续，或者请用户离开当前界面。"

/**
 * What the model is told of a launch refused for [reason], with what to do next for what was
 * [launched] (see [ToolResults.outcome]).
 */
internal fun launchRefusedLine(
    reason: LaunchRefusal,
    launched: LaunchTarget?,
): String {
    val byApp = launched == null || launched is LaunchTarget.App
    val next =
        when (reason) {
            LaunchRefusal.NOT_EXPORTED,
            LaunchRefusal.PERMISSION_NOT_HELD,
            LaunchRefusal.APP_OP_UNCONFIRMED,
            LaunchRefusal.ACTION_PERMISSION_NOT_HELD,
            -> if (byApp) APP_CANNOT_OPEN else OPEN_FROM_THE_APP

            LaunchRefusal.NO_DEFAULT_APP -> if (byApp) DO_NOT_RETRY else OPEN_ONE_OF_THEM

            LaunchRefusal.TASK_ELSEWHERE -> SWIPE_IT_AWAY

            LaunchRefusal.IN_USE_ON_MAIN,
            LaunchRefusal.IN_USE_BY_AGENT,
            LaunchRefusal.LOCKED,
            LaunchRefusal.REQUEST_REFUSED,
            -> DO_NOT_RETRY
        }
    return "手机拒绝打开它：${reason.hint}。$next"
}

/** What to do after a refusal that trying again would not change. */
private const val DO_NOT_RETRY = "不要重试同一个动作，换个办法，或者 end_not_done。"

/** An app whose start page an app keeps to itself: launching it again would be refused again. */
private const val APP_CANNOT_OPEN = "这个 App 这样打不开，不要再用 phone_launch 打开它；换个办法，或者 end_not_done。"

/** A link or intent to a page an app keeps to itself: the app's own start page may still lead there. */
private const val OPEN_FROM_THE_APP =
    "不要重试同一个动作；先用 phone_launch app=… 打开能打开它的 App（不知道包名先用 phone_apps 查），再从 App 里进到这一页。"

/** A link or intent several apps handle, none of them the default. */
private const val OPEN_ONE_OF_THEM =
    "不要重试同一个动作；用 phone_launch app=… 打开其中一个 App（不知道包名先用 phone_apps 查）。"

/** A page whose app's one task may be elsewhere: closing it there lets it open here. */
private const val SWIPE_IT_AWAY =
    "用 ask_user 请用户在最近任务里把这个 App 划掉（这样会在那边关掉它），然后再打开一次；用户做不到就 " +
        ToolResults.END_BLOCKED + "。"

/** An element by ref, touched at its center when it is not pressed by accessibility; its text gives the hint. */
private val REF_AIMED = Aimed("这个元素的中心", "点下去", "点", "", "再用新的 screen 和编号", "用它的 screen 和编号")

/** A tap at [point]. */
internal fun tapAt(point: Target.Point): Aimed =
    Aimed(
        where = "坐标 ${point.shown()} 那一点",
        pressing = "点下去",
        verb = "点",
        moved =
            "坐标 ${point.shown()} 那一点上的东西和计划或批准时核对的那一屏不一样了" +
                "（新出现了窗口或控件，或者那里的控件或文字变了），这一步没有执行。",
        next = "再用新的 screen 和坐标或编号",
        byIt = "用它的 screen 和坐标或编号",
    )

/**
 * A swipe from [start]: it takes no ref, and is stale for what may take it where it starts, or for
 * the display's size or how it takes touches.
 */
internal fun swipeFrom(start: Target.Point): Aimed =
    Aimed(
        where = "从坐标 ${start.shown()} 起的这次滑动的起点",
        pressing = "按下去",
        verb = "滑",
        moved =
            "从坐标 ${start.shown()} 起的这次滑动和计划或批准时核对的那一屏对不上了" +
                "（起点上新出现了窗口或控件、那里的控件或文字变了，或者屏幕的尺寸或触摸设置变了），" +
                "这一步没有执行。",
        next = "再按它的坐标决定怎么滑",
        byIt = "按它的坐标决定怎么滑",
    )
