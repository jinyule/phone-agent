package dev.phoneagent.app.adapters.screen

import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds

/**
 * What every run of one [AndroidScreen] shares; built by [portParts], which has [observer] capture
 * through these very [reads].
 *
 * @param options the port's options: its [timings], its [injector], and the policy's tuning, by
 *   which it judges swipes as the policy does ([AndroidScreen.Options.tuning]).
 * @property reads where the port's reads of the display are made, off the call ([IsolatedReads]):
 *   those [observer] registers and makes before an action, the second read of a tap's or ENTER's
 *   late phase ([lateRead]), and the look at the top window before a frame ([AndroidScreen.frame]).
 */
internal class PortParts(
    val surface: SurfaceRef,
    val system: ScreenSystem,
    val analyzer: SnapshotAnalyzer,
    val observer: ScreenObserver,
    options: AndroidScreen.Options,
    val reads: IsolatedReads,
) {
    /** Waits and gesture durations. */
    val timings: ScreenTimings = options.timings

    /** Privileged input, `null` without the helper ([AndroidScreen.Options.injector]). */
    val injector: InputInjector? = options.injector

    /** The press rules the policy judges swipes by (`PolicyTuning.press` of [AndroidScreen.Options.tuning]). */
    val press: PressRules = options.tuning.press

    /**
     * How many cells either way of a touch's point the policy judges it by on a screen that does
     * not say how its display takes touches (`PolicyTuning.unknownReachCells` of
     * [AndroidScreen.Options.tuning]).
     */
    val unknownReachCells: Int = options.tuning.unknownReachCells

    /** How often the display samples a gesture, as far as this port has seen. */
    val samples: GestureSamples = GestureSamples(surface.kind == SurfaceKind.MAIN, press)
}

/**
 * One action against one fresh read ([baseline]) of the display: perform it through the fallback
 * chains, let the display settle, read it back at the baseline's detail, and judge the effect. A
 * tap or ENTER that changed nothing waits up to [ScreenTimings.lateWindowMs] more for a window to
 * come up or change, and is then read again; that late phase ends by
 * [ScreenTimings.lateDeadlineMs] after the action started ([Baseline.started], [finish]).
 * The outcome's diff compares [compareWith] (the screen the action was planned on, the latest one
 * when none was named, `null` when the named one was forgotten or there is none) with the screen
 * after. A press by ref that the fresh read gives to another element than the planned snapshot
 * does, or than the one the policy judged it on does ([NodeActions.press]), is stale (MOVED) and
 * not made. So is a touch at a point the planned snapshot gives (a tap at coordinates, a swipe, a
 * tap by ref made as a touch at the element's center) when the display is no longer the size that
 * snapshot was read at ([resized]). A tap at a point, and a swipe that presses where it starts
 * ([Aim.AtPixel.presses]), is made only when it would reach there what the screens it names show
 * ([PointCheck]), or would once the digits of the labels of windows are left out (a clock ticked):
 * then [check] is told so ([PointCheck.found], [TouchMatch.DIGITS_ONLY]). A swipe is not made
 * either when the display takes touches otherwise than on the screen the policy judged it on,
 * [judgedOn], when the action begins ([touchChanged]), or otherwise than then just before any level
 * makes it ([touchNow]), nor, on the main display, when the display now samples gestures more
 * slowly than the snapshot it was planned on says
 * ([GestureSamples.slowerThan]); the screen read after any action says the slowest sample seen
 * ([GestureSamples.stamped]).
 *
 * Once nothing above found the action stale, refused or not to be attempted, and before anything
 * reaches the device, [baseline] is registered as a snapshot and [check] asked on it, once, with
 * how the aim was found (`judgedAgain`); the action is made only when it answers `true`, else it
 * is stale (REJUDGED) with that snapshot as its screen after. An element aimed at by ref has, in that snapshot, the
 * ref it was planned by, which [AndroidScreen] makes sure of before the run. ENTER and typing
 * without a target go to the field holding input focus, looked at once [check] answered, only when
 * it is the field of that snapshot the policy judged them by ([FocusedField.enteredIn],
 * [FocusedField.typedInto], [FocusedField.kept]); else they are stale (MOVED), nothing done.
 */
@Suppress(
    "LongParameterList", // The run's port, display and read, the screens it is checked against, and its check.
    "TooManyFunctions", // One run's steps on one read; what it finds before its check is shared with the question.
)
internal class ActionRun(
    private val parts: PortParts,
    private val host: ScreenHost,
    private val geometry: DisplayGeometry,
    private val baseline: Baseline,
    private val compareWith: ScreenSnapshot?,
    private val judgedOn: ScreenSnapshot? = null,
    private val check: ActionCheck,
) {
    private val lateDeadline = baseline.started + parts.timings.lateDeadlineMs.milliseconds
    private val displayId = parts.surface.displayId
    private val timings = parts.timings
    private val before = baseline.read
    private val ownPackage = parts.system.ownPackage
    private val agentDisplay = parts.surface.kind == SurfaceKind.AGENT
    private val actuator =
        Actuator(host, parts.surface, geometry, timings, parts.injector) {
            Aims.ownAt(before, it, ownPackage)
        }

    /**
     * The display is not the size [compareWith] says it was read at (its [ScreenSnapshot.touch]):
     * it turned, or its window was resized, so a point the planned snapshot gives may lie on
     * something else now, and the policy judged what lay there then. No gesture or injection is
     * made at such a point. A snapshot that does not say its display's size is not compared.
     */
    private val resized: Boolean =
        compareWith?.touch?.let { it.widthPx != geometry.width || it.heightPx != geometry.height } == true

    /**
     * The display takes touches otherwise than [judgedOn] says it did when the policy judged the
     * action on it (its [ScreenSnapshot.touch]), as the read the action began with found it
     * ([takesTouchesOtherwise]). Such a swipe is not made; nor is one the display changed for
     * since, which is looked at again just before every level makes it ([touchNow]).
     */
    private val touchChanged: Boolean = takesTouchesOtherwise(judgedOn?.touch, geometry.touch)

    /** The windows at a touch's pixel, looked at again just before it is made ([PointCheck.lastLook]). */
    private val look = LastLook { PointCheck.lastLook(before, host.windowsOn(displayId), it) }

    /** Performs [action] aimed at [aim]. */
    suspend fun perform(
        action: UiAction,
        aim: Aim,
    ): ActionOutcome =
        when (val early = early(action, aim)) {
            Early.OwnUi -> {
                Outcomes.OWN_UI
            }

            is Early.Typing -> {
                type(early.action, aim)
            }

            is Early.Stale -> {
                staleBy(early.subject, early.reason, early.why)
            }

            is Early.Pressing -> {
                pressed(early.action, early.aim, early.press)
            }

            is Early.Unmade -> {
                ChangeWatch.watching(host.events, displayId, timings) { watch ->
                    watch.ignore(before.systemBars)
                    finish(early.result, watch, timings.settleCapMs)
                }
            }

            is Early.Checked -> {
                judgedAgain(parts.observer, baseline, check, aim, early.match)
                    ?: ChangeWatch.watching(host.events, displayId, timings) { watch ->
                        watch.ignore(before.systemBars)
                        finish(gesture(action, aim), watch, timings.settleCapMs, late = opensPages(action))
                    }
            }
        }

    /**
     * The reason [perform] would give [action], aimed at [aim], as stale before it asks its check,
     * on this run's read; `null` when it would ask it, or end otherwise. It is found by the very
     * step [perform] takes first ([early]); nothing is logged, registered or done on the device.
     */
    fun staleBeforeCheck(
        action: UiAction,
        aim: Aim,
    ): StaleReason? =
        when (val early = early(action, aim)) {
            is Early.Stale -> early.reason
            is Early.Unmade -> (early.result as? Actuator.Result.Stale)?.reason
            Early.OwnUi, is Early.Typing, is Early.Pressing, is Early.Checked -> null
        }

    /**
     * What [perform] finds of [action], aimed at [aim], before it asks its check: on this app's
     * UI; typing, which [type] checks; stale (a press by ref the fresh read gives elsewhere, or a
     * touch at its center on a [resized] display; a touch at a point on a resized display, or that
     * something else would take there now); a press by ref to make; an action the port does not
     * make ([unmade]); or one to judge again and make.
     */
    private fun early(
        action: UiAction,
        aim: Aim,
    ): Early {
        // A tap at a point, or a swipe that presses where it starts.
        val point = (aim as? Aim.AtPixel)?.takeIf { it.presses.isNotEmpty() }
        val found = foundAt(point, before, ownPackage)
        val stale = found.stale
        return when {
            Aims.onOwnUi(aim, before, ownPackage) -> {
                Early.OwnUi
            }

            action is UiAction.Type -> {
                Early.Typing(action)
            }

            action is UiAction.Tap && aim is Aim.AtElement -> {
                press(action, aim)
            }

            resized && (action is UiAction.Tap || action is UiAction.Swipe) -> {
                Early.Stale(
                    "a point planned on ${compareWith?.id}",
                    StaleReason.MOVED,
                    resizedFrom(compareWith, geometry),
                )
            }

            point != null && stale != null -> {
                // Only the coordinates and the reason: nothing of what the screen shows.
                val what = if (action is UiAction.Swipe) "the swipe from" else "the tap at"
                Early.Stale("$what (${point.point.x},${point.point.y})", stale, "what takes it there")
            }

            else -> {
                unmade(action, aim)?.let(Early::Unmade) ?: Early.Checked(found.match)
            }
        }
    }

    /**
     * What [action], aimed at [aim], ends with when the port knows before it is judged again that
     * it is not to be made, `null` when it may be: a swipe on a display that takes touches
     * otherwise than when it was judged ([touchChanged], MOVED) or, on the main display, samples
     * gestures more slowly ([GestureSamples.slowerThan]); a key or a scroll that would act on this
     * app: BACK and HOME on the window in front (the focused one, else the top-most), ENTER on the
     * field holding input focus, a scroll without a target while this app is in front. Such an
     * action registers no read and asks no check, and ends as it did when these were looked at
     * after the check. What must be looked at just before the device is touched is looked at
     * there: the windows at a touch's pixel ([LastLook]), the display's size and touch before every
     * level of a swipe ([touchNow]), how slowly the main display samples a swipe, again ([gesture]),
     * the field ENTER goes to ([key]).
     */
    private fun unmade(
        action: UiAction,
        aim: Aim,
    ): Actuator.Result? =
        when (action) {
            is UiAction.Swipe -> {
                when {
                    touchChanged -> {
                        // Only sizes, slops and times: nothing of what the screen shows.
                        val why = touchFrom(judgedOn, geometry)
                        Log.i(
                            AndroidScreen.TAG,
                            "the swipe judged on ${judgedOn?.id} is stale: ${StaleReason.MOVED} ($why)",
                        )
                        Actuator.Result.Stale(StaleReason.MOVED)
                    }

                    parts.samples.slowerThan(compareWith, host, displayId) -> {
                        Actuator.Result.NotDone(SAMPLED_SLOWER)
                    }

                    else -> {
                        null
                    }
                }
            }

            is UiAction.Scroll -> {
                // Without a target, the main list is the front window's: none while this app is in front.
                Actuator.Result.Refused.takeIf { aim == Aim.Anywhere && before.frontPackage == ownPackage }
            }

            is UiAction.Key -> {
                val own =
                    when (action.key) {
                        SystemKey.ENTER -> {
                            Aims.focusedEditable(host.windowsOn(displayId))?.packageName?.toString() ==
                                ownPackage
                        }

                        SystemKey.BACK, SystemKey.HOME -> {
                            before.frontPackage == ownPackage
                        }
                    }
                Actuator.Result.Refused.takeIf { own }
            }

            is UiAction.Tap, is UiAction.Type, is UiAction.SetWheel -> {
                null
            }
        }

    private suspend fun gesture(
        action: UiAction,
        aim: Aim,
    ): Actuator.Result =
        when (action) {
            is UiAction.Tap -> {
                // A tap by ref is a press ([press]); a tap always has a target.
                val pixel = (aim as? Aim.AtPixel)?.pixel ?: error("a tap here is at a pixel")
                actuator.tapAt(pixel, action.long, look)
            }

            is UiAction.Scroll -> {
                actuator.scroll(containerOf(aim, before, geometry, ownPackage), action.direction)
            }

            is UiAction.Swipe -> {
                // Before every level: the display as judged; and one that presses where it starts
                // is looked at there again, as a tap is. The actuator does not make one within the
                // slop on the display's pixels ([Actuator.swipe]). The sampling is looked at again
                // once the check answered: it may have slowed down while the check ran.
                val pressing = (aim as? Aim.AtPixel)?.presses?.isNotEmpty() == true
                val atStart =
                    LastLook { pixel ->
                        touchNow(host, displayId, geometry, judgedOn) ?: if (pressing) look.at(pixel) else null
                    }
                val from = geometry.toPixel(action.from)
                if (parts.samples.slowerThan(compareWith, host, displayId)) {
                    Actuator.Result.NotDone(SAMPLED_SLOWER)
                } else {
                    actuator.swipe(from, geometry.toPixel(action.to), action.durationMs, atStart, parts.press)
                }
            }

            is UiAction.Key -> {
                key(action.key)
            }

            is UiAction.Type, is UiAction.SetWheel -> {
                error("${action::class.simpleName} is not a gesture")
            }
        }

    /**
     * Presses [key]; one that would act on this app was refused before ([unmade]). ENTER goes to
     * the field holding input focus, looked at again here, only when it is the one the policy
     * judged it by on [before] ([FocusedField.enteredIn], [FocusedField.kept]): another one, or
     * none where one was judged, is stale (MOVED); none where none was judged fails as it says. A
     * field of this app that took focus since is refused, as before the check.
     */
    private suspend fun key(key: SystemKey): Actuator.Result {
        // Only ENTER acts on a field; BACK and HOME skip the focus lookup.
        if (key != SystemKey.ENTER) return actuator.key(key, null)
        val windows = host.windowsOn(displayId)
        val field = Aims.focusedEditable(windows)
        val judged = FocusedField.enteredIn(before, baseline.detail)
        return when {
            field?.packageName?.toString() == ownPackage -> {
                Actuator.Result.Refused
            }

            field == null && judged == null -> {
                actuator.key(key, null)
            }

            field == null || !FocusedField.kept(field, windows, judged) -> {
                Log.i(AndroidScreen.TAG, "ENTER is stale: ${StaleReason.MOVED} ($FOCUS_MOVED)")
                Actuator.Result.Stale(StaleReason.MOVED)
            }

            else -> {
                // The field was looked at once the check answered: a stop then ends it here.
                currentCoroutineContext().ensureActive()
                actuator.key(key, field)
            }
        }
    }

    /**
     * Presses [aim] where the planned snapshot, and the judged one, give the press
     * ([NodeActions.press]); a press the fresh read gives elsewhere, or a touch at the center that
     * would reach something else there now, touches nothing and is stale (MOVED). Without a node to
     * press, it is a touch at the one pixel of the element's center cell, as a tap at that cell is
     * made ([PointCheck.center], [DisplayGeometry.toPixel]): the touch the policy judged the press
     * by, checked at that pixel, and not made when the display was [resized].
     */
    private fun press(
        action: UiAction.Tap,
        aim: Aim.AtElement,
    ): Early {
        val subject = "@${aim.planned.ref} planned on ${aim.planned.on}"
        // No node takes it: a touch at the center, which a turned display puts elsewhere.
        if (resized && NodeActions.pressTarget(aim.element, before, baseline.detail, action.long) == null) {
            return Early.Stale(
                subject,
                StaleReason.MOVED,
                "the touch at its center, ${resizedFrom(compareWith, geometry)}",
            )
        }
        val center = PointCheck.center(aim.element, action.long, geometry)
        return when (val press = NodeActions.press(aim, before, baseline.detail, center, ownPackage)) {
            is Press.Elsewhere -> {
                // Only the ref, the screen id and the reason: nothing of what the screen shows.
                val allowed = AndroidScreen.allowedOn(aim.planned.on, aim.judged?.on)
                Early.Stale("$subject$allowed", press.reason, "the press")
            }

            is Press.To -> {
                Early.Pressing(action, aim, press)
            }
        }
    }

    /** Makes [press] of [aim] once its check lets it. */
    private suspend fun pressed(
        action: UiAction.Tap,
        aim: Aim.AtElement,
        press: Press.To,
    ): ActionOutcome =
        judgedAgain(parts.observer, baseline, check, aim)
            ?: ChangeWatch.watching(host.events, displayId, timings) { watch ->
                watch.ignore(before.systemBars)
                val probe =
                    WatchProbe(watch, parts.system, timings, ClickedWindow(aim.element, before)) {
                        host.windowsOn(displayId)
                    }
                val result = actuator.tap(press.center, press.element?.node, action.long, probe, look)
                finish(result, watch, timings.settleCapMs, late = true)
            }

    private fun fieldFor(aim: Aim): Pair<AccessibilityNodeInfo?, String> =
        when (aim) {
            is Aim.AtElement -> {
                aim.element.node.takeIf { it.isEditable } to "that element is not a text field; tap it first"
            }

            is Aim.AtPixel -> {
                Aims.editableAt(before, aim.pixel)?.node to "there is no text field at that point"
            }

            Aim.Anywhere -> {
                Aims.focusedEditable(host.windowsOn(displayId)) to
                    "no text field has focus; name the field to type into"
            }
        }

    private suspend fun type(
        action: UiAction.Type,
        aim: Aim,
    ): ActionOutcome {
        val (field, missing) = fieldFor(aim)
        val shown = field?.let(TextEntry::read) as? TextEntry.Shown.Text
        return when {
            field == null -> {
                Outcomes.failed(missing)
            }

            field.packageName?.toString() == ownPackage -> {
                Outcomes.OWN_UI
            }

            shown == null -> {
                Outcomes.failed("the text field disappeared")
            }

            else -> {
                // Without a target, the field is the focused one, looked at once the check answered.
                val focusMoved = {
                    aim == Aim.Anywhere &&
                        !FocusedField.kept(
                            field,
                            host.windowsOn(displayId),
                            FocusedField.typedInto(before, baseline.detail),
                        )
                }
                judgedAgain(parts.observer, baseline, check, aim)
                    ?: (if (focusMoved()) moved("typing into the focused field", FOCUS_MOVED) else null)
                    ?: ChangeWatch.watching(host.events, displayId, timings) { watch ->
                        watch.ignore(before.systemBars)
                        // The focus was looked at once the check answered: a stop then ends it here.
                        currentCoroutineContext().ensureActive()
                        typeInto(field, shown, action, watch)
                    }
            }
        }
    }

    private suspend fun typeInto(
        field: AccessibilityNodeInfo,
        shown: TextEntry.Shown.Text,
        action: UiAction.Type,
        watch: ChangeWatch,
    ): ActionOutcome {
        val request =
            TextEntry.Request(
                action.text,
                action.append,
                shown.text,
                formatting = TextEntry.formattingOf(field),
            )
        val label = FieldLabel.of(field)
        val clipboard = RestoreTracking(parts.system.clipboard)
        val entered =
            TextEntry.enter(request, field.isPassword, levels(field, watch, shown, clipboard)) { settle ->
                if (settle) watch.awaitSettled(timings.readbackCapMs)
                TextEntry.read(field, label)
            }
        // A clipboard that could not be restored is reported, and the field is not submitted.
        val result =
            when {
                entered is TextEntry.Result.Failure -> {
                    val lost = if (clipboard.lost) "; the user's clipboard could not be restored" else ""
                    Actuator.Result.NotDone(entered.explain(action.submit) + lost)
                }

                clipboard.lost -> {
                    Actuator.Result.NotDone(TextEntry.clipboardLost(action.submit))
                }

                action.submit -> {
                    submit(field)
                }

                else -> {
                    Actuator.Result.Done(Actuator.Via.NODE)
                }
            }
        return finish(result, watch, if (action.submit) timings.settleCapMs else timings.quietMs)
    }

    /**
     * Sends [field]'s IME action once typing entered the text. Typing reached the device first: a
     * stop since then, or while the field was read again, sends nothing more.
     */
    private suspend fun submit(field: AccessibilityNodeInfo): Actuator.Result {
        field.refresh()
        // The field was read again after typing: a stop since then ends it here, nothing submitted.
        currentCoroutineContext().ensureActive()
        val pressed = actuator.enter(field)
        return if (pressed is Actuator.Result.NotDone) {
            Actuator.Result.NotDone("the text was entered but not submitted: ${pressed.reason}")
        } else {
            pressed
        }
    }

    private fun levels(
        field: AccessibilityNodeInfo,
        watch: ChangeWatch,
        shownBefore: TextEntry.Shown,
        clipboard: ClipboardAccess,
    ): List<Pair<TextEntry.Level, TextEntry.Attempt>> =
        listOf(
            TextEntry.Level.SET_TEXT to EntryLevels.setText(field),
            TextEntry.Level.IME_CONNECTION to
                if (agentDisplay) {
                    // The connection goes to the system's input target, which may be the user's
                    // field. The agent display cannot take the top focus.
                    TextEntry.Attempt { TextEntry.Sent.Skipped("not used on the background display") }
                } else {
                    EntryLevels.imeConnection(field, host) {
                        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        watch.awaitSettled(timings.readbackCapMs)
                        field.refresh()
                    }
                },
            TextEntry.Level.PASTE to
                EntryLevels.paste(field, clipboard) {
                    watch.awaitUntil(timings.pasteWaitMs) { TextEntry.read(field) != shownBefore }
                },
        )

    /**
     * Settles, reads back and builds the outcome of [result]. With [late] (a tap or ENTER), an action
     * done whose read back shows no change waits up to [ScreenTimings.lateWindowMs] more for a
     * window to come up or change on the display: a page another app starts may be drawn after
     * the click's own events have gone quiet. That bound is for the wait for a window event only:
     * once one came, the display settles again (at most [ScreenTimings.settleCapMs]) and is read
     * back again, and the wait, that settle and that read all end by [lateDeadline]
     * ([ScreenTimings.lateDeadlineMs] after the action started; see [lateRead]). The blocking calls
     * of that read are made off the action ([IsolatedReads]), so the deadline holds while one of them
     * blocks. The first read back and the read before the action are made off the action too, but
     * have no deadline of their own: the caller's (the tool's budget, a stop) ends the action while
     * one of their calls blocks, and the read given up registers nothing. A window that came while the display
     * was then not settled and read again in time is noted on the outcome
     * ([dev.phoneagent.core.ports.OutcomeNote.LATE_READ_UNFINISHED]), whose screen is the first read
     * back. Other events in that time (content changing in a window) neither end the wait nor make
     * another read.
     *
     * With the defaults, a page drawn up to about 2.3 s after the click (0.3 s of quiet, then the
     * 2 s wait) is this action's only when the click's own event came at once, the first read back
     * showed no change and was quick, and no other window event came earlier in the wait (it ends
     * the wait). Not on this path: an app that first updates the old page (the first read back is
     * CHANGED), and a page that sends only content events. The same ref pressed again within the
     * wait is pressed again: nothing here keeps it from running twice.
     */
    private suspend fun finish(
        result: Actuator.Result,
        watch: ChangeWatch,
        settleMs: Long,
        late: Boolean = false,
    ): ActionOutcome {
        // Nothing was touched: nothing to wait for or read back.
        val untouched =
            when (result) {
                Actuator.Result.Refused -> Outcomes.OWN_UI
                is Actuator.Result.Stale -> Outcomes.stale(result.reason)
                is Actuator.Result.Done, is Actuator.Result.NotDone -> null
            }
        if (untouched != null) return untouched
        if (!(result is Actuator.Result.Done && result.settled)) {
            watch.awaitSettled(if (result is Actuator.Result.Done) settleMs else timings.quietMs)
        }
        val steps = LateSteps.of(parts, host, geometry, baseline.detail, watch)
        val read =
            if (late && result is Actuator.Result.Done) {
                lateRead(baseline, lateDeadline, parts.reads, steps)
            } else {
                ReadAfter(steps.read())
            }
        val after = read.snapshot
        val diff = compareWith?.let { parts.analyzer.diff(it, after) }
        return when (result) {
            is Actuator.Result.Done -> {
                ActionOutcome(ActionOutcome.Status.Ok, baseline.effectOf(after), after, diff, read.notes)
            }

            is Actuator.Result.NotDone -> {
                ActionOutcome(
                    ActionOutcome.Status.Failed(result.reason),
                    ActionOutcome.Effect.UNKNOWN,
                    after,
                    diff,
                )
            }

            Actuator.Result.Refused, is Actuator.Result.Stale -> {
                error("refusals and stale touches return before the display is read")
            }
        }
    }
}

/** Whether [action] may open a page that comes up after the display settled: a tap, or ENTER. */
private fun opensPages(action: UiAction): Boolean =
    action is UiAction.Tap || (action is UiAction.Key && action.key == SystemKey.ENTER)

/**
 * Why a swipe on the main display was not made when the display samples gestures more slowly now
 * than when it was planned ([GestureSamples.slowerThan]). Fixed text; the screen read after it says
 * the slower sample. Core's test fixtures hold it too (`PortTexts.SAMPLED_SLOWER`), which the replay
 * scenarios script; tests compare the two.
 */
private const val SAMPLED_SLOWER =
    "the display now sends the moves of a swipe more slowly than when the screen was read, so the " +
        "swipe was not made"

/**
 * Why ENTER or typing without a target was not made: the field holding input focus is not the one
 * the policy judged it by ([FocusedField.kept]). Fixed text, nothing the screen shows.
 */
private const val FOCUS_MOVED = "the field with input focus is not the focused field of the read it was judged on"

/**
 * Not made: what [subject] names is stale (MOVED), for [why]. Only refs, screen ids and sizes are
 * logged, nothing of what the screen shows.
 */
private fun moved(
    subject: String,
    why: String,
): ActionOutcome = staleBy(subject, StaleReason.MOVED, why)

/** [subject] is stale for [reason], logged with [why]: only refs, ids and coordinates, nothing the screen shows. */
private fun staleBy(
    subject: String,
    reason: StaleReason,
    why: String,
): ActionOutcome {
    Log.i(AndroidScreen.TAG, "$subject is stale: $reason ($why)")
    return Outcomes.stale(reason)
}

/** How [geometry]'s display differs in size from the one [planned] was read at ([ActionRun]'s `resized`). */
private fun resizedFrom(
    planned: ScreenSnapshot?,
    geometry: DisplayGeometry,
): String {
    val then = planned?.touch
    return "the display is ${geometry.width}x${geometry.height}, not ${then?.widthPx}x${then?.heightPx}"
}

/** The container a scroll aimed at [aim] on [before] scrolls; `null` for the screen. */
private fun containerOf(
    aim: Aim,
    before: TreeRead,
    geometry: DisplayGeometry,
    ownPackage: String,
): NodeTarget? =
    when (aim) {
        is Aim.AtElement -> Aims.scrollableAround(aim.element, geometry) ?: aim.element.target
        is Aim.AtPixel -> Aims.scrollableAt(before, aim.pixel)?.target
        Aim.Anywhere -> Aims.mainScrollable(before, ownPackage)?.target
    }

/**
 * How [geometry]'s display takes touches next to how the one [judged] was read from did
 * ([ActionRun]'s `touchChanged`): sizes, slops and times only.
 */
private fun touchFrom(
    judged: ScreenSnapshot?,
    geometry: DisplayGeometry,
): String = "the display takes touches as ${said(geometry.touch)}, not ${said(judged?.touch)}"

/**
 * The display takes touches otherwise than [then] says, [now] being how it takes them: another
 * size, touch slop or long-press time, or none said now. Whether a swipe is a press, and which,
 * was judged by those ([PressRules]). Nothing is compared when [then] is `null` (a screen that does
 * not say how its display took touches), nor is how often the display samples a gesture
 * ([GestureSamples.slowerThan]).
 */
private fun takesTouchesOtherwise(
    then: TouchSurface?,
    now: TouchSurface?,
): Boolean =
    then != null &&
        (
            now == null || now.widthPx != then.widthPx || now.heightPx != then.heightPx ||
                now.touchSlopPx != then.touchSlopPx || now.longPressTimeoutMs != then.longPressTimeoutMs
        )

/**
 * Why a swipe judged on [judgedOn] must not be made now, read from display [displayId] of [host]
 * just before a level makes it (the gesture, the helper after the system refused the gesture, the
 * helper on the agent display): it is no longer the size the swipe's pixels were worked out for
 * ([geometry]), or it takes touches otherwise than when the action began ([geometry]'s touch,
 * [takesTouchesOtherwise]); MOVED either way, `null` when neither. The action began only on a
 * display taking touches as the screen the swipe was judged on says ([ActionRun]'s `touchChanged`),
 * so this is how it took them then as well; when that screen does not say, the display still
 * takes touches as it did when the action began. Only sizes, slops and times are logged, nothing
 * of what the screen shows.
 */
private fun touchNow(
    host: ScreenHost,
    displayId: Int,
    geometry: DisplayGeometry,
    judgedOn: ScreenSnapshot?,
): StaleReason? {
    val size = host.displaySize(displayId)
    val now = size?.let { host.touchOf(displayId, it) }
    val resizedSince = size == null || size.width != geometry.width || size.height != geometry.height
    if (!resizedSince && !takesTouchesOtherwise(geometry.touch, now)) return null
    val sized = size?.let { "${it.width}x${it.height}" } ?: "gone"
    Log.i(
        AndroidScreen.TAG,
        "the swipe judged on ${judgedOn?.id} is stale just before it is made: ${StaleReason.MOVED} " +
            "(the display is $sized and takes touches as ${said(now)}, " +
            "not ${geometry.width}x${geometry.height} and ${said(geometry.touch)})",
    )
    return StaleReason.MOVED
}

/** [touch]'s size, touch slop and long-press time, or "unknown". */
private fun said(touch: TouchSurface?): String =
    touch?.run { "${widthPx}x$heightPx, slop $touchSlopPx px, long press $longPressTimeoutMs ms" } ?: "unknown"

/**
 * [ClickProbe] over the action's open [watch]: within [ScreenTimings.quietMs], an event the click
 * may have caused counts as its change:
 * - any event of the [clicked] window;
 * - a window state change of the clicked window's package (a dialog or screen of its own);
 * - a windows change after which [windows] show the click's mark ([ClickedWindow.changedIn]).
 *
 * Other packages' state changes, and windows changes that leave the clicked window's place as
 * it was, do not count: they come from elsewhere (a toast, a heads-up, another app's window).
 */
private class WatchProbe(
    private val watch: ChangeWatch,
    private val system: ScreenSystem,
    private val timings: ScreenTimings,
    private val clicked: ClickedWindow,
    private val windows: () -> List<AccessibilityWindowInfo>,
) : ClickProbe {
    override fun nowMs(): Long = system.uptimeMs()

    override suspend fun changed(): Boolean = watch.awaitChange(timings.quietMs, ::causedByTheClick)

    private fun causedByTheClick(event: A11yEvent): Boolean =
        when {
            event.windowId == clicked.id -> true
            event.type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> clicked.ownPackage(event.packageName)
            event.type == AccessibilityEvent.TYPE_WINDOWS_CHANGED -> clicked.changedIn(windows())
            else -> false
        }
}

/**
 * The window a click went to, as the read before the click found it: its [id] and package
 * ([pkg]), whether it was the application window in [front], and the ids of the windows then
 * ([known]).
 */
private class ClickedWindow(
    val id: Int,
    val pkg: String?,
    val front: Boolean,
    val known: Set<Int>,
) {
    /** The window of [element] in the read [before] the click. */
    constructor(element: ReadElement, before: TreeRead) : this(
        id = element.place.windowId,
        pkg = element.windowPackage,
        front = before.topWindow == element.place.windowId,
        known = before.windowPackages.keys,
    )

    /** Whether [packageName] is the clicked window's package, which must be known. */
    fun ownPackage(packageName: String?): Boolean = pkg != null && packageName == pkg

    /**
     * Whether [now] shows the windows changed by the click: a window of [pkg] that was not there
     * (a dialog, a menu), or, for a window that was in [front], another one in front instead (it
     * closed, or opened another app).
     */
    fun changedIn(now: List<AccessibilityWindowInfo>): Boolean {
        val opened =
            ScreenReader.contentWindows(now).any { it.id !in known && ownPackage(it.root?.packageName?.toString()) }
        return opened || (front && ScreenReader.topApp(now)?.first?.id != id)
    }
}

/**
 * What [PointCheck.found] finds on [read] of the presses of [point]: the first reason one of them is
 * stale; [TouchMatch.DIGITS_ONLY] when one was found only with digits left out, so the check is
 * told. Without a point, nothing is stale and the match is exact.
 */
internal fun foundAt(
    point: Aim.AtPixel?,
    read: TreeRead,
    ownPackage: String,
): PointFinding {
    val found = point?.touches?.map { PointCheck.found(point.screens, read, it, ownPackage) }.orEmpty()
    val digits = found.any { it.match == TouchMatch.DIGITS_ONLY }
    return PointFinding(
        found.firstNotNullOfOrNull(PointFinding::stale),
        if (digits) TouchMatch.DIGITS_ONLY else TouchMatch.EXACT,
    )
}

/**
 * `null` when the action aimed by [aim] may be made: [baseline], registered by [observer] as a
 * snapshot, judged again by [check], told how what the action aims at was found on it ([match]:
 * [TouchMatch.DIGITS_ONLY] for a touch at a point found only with digits left out,
 * [PointCheck.found]). Else what it ends with, nothing done: stale (REJUDGED) with the snapshot as
 * its screen after when [check] answers `false`. When it answers `true` once the action was
 * cancelled, the cancellation is thrown, nothing done. An element aimed at by ref has, on that snapshot,
 * the ref it was planned by: [AndroidScreen] makes sure of that before the run.
 */
private suspend fun judgedAgain(
    observer: ScreenObserver,
    baseline: Baseline,
    check: ActionCheck,
    aim: Aim,
    match: TouchMatch = TouchMatch.EXACT,
): ActionOutcome? {
    val read = observer.register(baseline.capture, baseline.detail).snapshot
    if (check.proceed(read, match)) {
        // A check may answer after the action was cancelled (the runtime's finishes writing its
        // judgment first): nothing reaches the device then, and the cancellation goes on.
        currentCoroutineContext().ensureActive()
        return null
    }
    // Only refs and screen ids: nothing of what the screen shows.
    val subject = (aim as? Aim.AtElement)?.let { "@${it.planned.ref} planned on ${it.planned.on}" } ?: "the action"
    Log.i(AndroidScreen.TAG, "$subject is stale: ${StaleReason.REJUDGED} (judged again on ${read.id})")
    return ActionOutcome(ActionOutcome.Status.StaleRef(StaleReason.REJUDGED), ActionOutcome.Effect.UNKNOWN, read)
}

/** What [ActionRun] finds of an action before it asks its check ([ActionRun.perform]). */
private sealed interface Early {
    /** It would land on this app's UI. */
    data object OwnUi : Early

    /** Typing, [action], which finds its field and checks it itself. */
    class Typing(
        val action: UiAction.Type,
    ) : Early

    /** Stale for [reason]: what [subject] names, logged with [why] (refs, ids and coordinates only). */
    class Stale(
        val subject: String,
        val reason: StaleReason,
        val why: String,
    ) : Early

    /** [action], a press by ref of [aim] to make as [press], once judged again. */
    class Pressing(
        val action: UiAction.Tap,
        val aim: Aim.AtElement,
        val press: Press.To,
    ) : Early

    /** Not made, as [result] says, before it is judged again. */
    class Unmade(
        val result: Actuator.Result,
    ) : Early

    /** To judge again, told [match], and make. */
    class Checked(
        val match: TouchMatch,
    ) : Early
}
