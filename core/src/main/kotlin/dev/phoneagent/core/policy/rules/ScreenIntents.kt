package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.FieldClass
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.UiElement
import kotlin.math.abs

/** Intents of gestures and input on a known screen (policy-rules.md §2). */
internal class ScreenIntents(
    private val reading: Reading,
) {
    private val tuning = reading.tuning
    private val risks = reading.risks
    private val pages = reading.pages
    private val fields = reading.fields
    private val searches = reading.searches

    fun resolve(
        step: ScreenStep,
        screen: ScreenSnapshot,
    ): ActionIntent =
        when (step) {
            is Step.Tap -> tap(step, screen)
            is Step.Type -> type(step, screen)
            is Step.Scroll -> scroll(step, screen)
            is Step.Swipe -> swipe(step, screen)
            is Step.Key -> key(step.key, screen)
        }

    /**
     * [step] may send something to someone on [screen] (policy-rules.md §6.3), whatever else it
     * does: it reaches out, or some reading of a control a tap or Enter may activate sends
     * ([Assessment.sends]). Its card then names the recipient and the draft.
     */
    fun sends(
        step: ScreenStep,
        screen: ScreenSnapshot,
    ): Boolean = resolve(step, screen).kind == IntentKind.OUTWARD || activated(step, screen)?.sends == true

    /** The action and target as read, independent of the ref assigned on each screen. */
    data class AsRead(
        val kind: IntentKind,
        val sends: Boolean,
        val label: String?,
        val fieldClass: FieldClass?,
    )

    /** What [step] does and to which control, taking [screen] as read whole. */
    fun asRead(
        step: ScreenStep,
        screen: ScreenSnapshot,
    ): AsRead {
        val read = screen.copy(partialWindows = emptySet())
        val intent = resolve(step, read)
        val label = intent.target?.let { Elements.label(it, read) }
        return AsRead(intent.kind, sends(step, read), label, intent.fieldClass)
    }

    /**
     * What a tap, Enter on a focused control, or a swipe that presses where it starts activates
     * (for the swipe every press it may be, [Reading.presses]); `null` for other steps.
     */
    private fun activated(
        step: ScreenStep,
        screen: ScreenSnapshot,
    ): Assessment? =
        when (step) {
            is Step.Tap -> risks.tap(step.aim, step.long, screen)
            is Step.Key -> if (step.key == SystemKey.ENTER) risks.pressed(screen) else null
            is Step.Swipe -> reading.presses(step, screen).ifEmpty { null }?.let { risks.at(step.from, it, screen) }
            is Step.Type, is Step.Scroll -> null
        }

    private fun tap(
        step: Step.Tap,
        screen: ScreenSnapshot,
    ): ActionIntent {
        val touched = risks.tap(step.aim, step.long, screen)
        return ActionIntent(touched.kind, screen.pkg, touched.target)
    }

    /**
     * Typing: a password, code or payment-password field is INPUT with that class (handed off);
     * submitting on a payment page pays; typing in the settings app changes settings, also when
     * submitted; submitting anywhere else but a search field reaches out.
     */
    private fun type(
        step: Step.Type,
        screen: ScreenSnapshot,
    ): ActionIntent {
        val field = if (step.aim == null) fields.typingTarget(screen) else Elements.byRef(screen, step.aim.ref)
        val fieldClass = if (field == null) FieldClass.PLAIN else fields.typingClass(field, screen)
        val searches = field != null && this.searches.isSearch(field, screen)
        val kind =
            when {
                fieldClass in Fields.HAND_OFF -> IntentKind.INPUT
                step.submit && pages.isPayment(screen) -> IntentKind.SPEND
                screen.pkg == Pages.SETTINGS -> IntentKind.SETTINGS
                step.submit && !searches -> IntentKind.OUTWARD
                else -> IntentKind.INPUT
            }
        return ActionIntent(kind, screen.pkg, field, fieldClass = fieldClass.takeIf { kind == IntentKind.INPUT })
    }

    /** Scrolling a picker or a slider in the settings app sets a value. */
    private fun scroll(
        step: Step.Scroll,
        screen: ScreenSnapshot,
    ): ActionIntent {
        val target = step.aim?.let { Elements.byRef(screen, it.ref) }
        val sets = target != null && screen.pkg == Pages.SETTINGS && target.role in ADJUSTERS
        return ActionIntent(if (sets) IntentKind.SETTINGS else IntentKind.NAVIGATE, screen.pkg, target)
    }

    /**
     * A swipe from a pay slider pays, also one only drawn (OCR, canvas); from a slider, picker or
     * toggle in the settings app it sets a value; sideways along a list row it may delete the row
     * (mail and chat lists swipe to delete). Each element its down may go to counts ([asSwipe]). One
     * that presses where it starts ([Reading.presses]) is the riskiest tap or long press it may be,
     * unless what it does as a swipe is more severe.
     */
    private fun swipe(
        step: Step.Swipe,
        screen: ScreenSnapshot,
    ): ActionIntent {
        val start = risks.at(step.from, long = false, screen)
        val dx = abs(step.to.x - step.from.x)
        val sideways = dx >= tuning.rowSwipeMin && dx > abs(step.to.y - step.from.y)
        val (kind, element) =
            if (start.kind == IntentKind.SPEND) {
                IntentKind.SPEND to start.target
            } else {
                asSwipe(start, sideways, screen, tuning)
            }
        val pressed = activated(step, screen)
        return if (pressed == null || severity(kind) > severity(pressed.kind)) {
            ActionIntent(kind, screen.pkg, element)
        } else {
            ActionIntent(pressed.kind, screen.pkg, pressed.target)
        }
    }

    /**
     * Enter: on a payment page it pays; in a field it submits unless the field searches; on a
     * focused control it activates it; with nothing focused it submits unless every field searches.
     * Submitting changes settings in the settings app, as typing there does, and sends elsewhere.
     */
    private fun key(
        key: SystemKey,
        screen: ScreenSnapshot,
    ): ActionIntent {
        val focused = screen.elements.firstOrNull { ElementState.FOCUSED in it.states }
        val pressed = risks.pressed(screen)
        val kind =
            when {
                key != SystemKey.ENTER -> IntentKind.NAVIGATE
                pressed != null -> pressed.kind
                pages.isPayment(screen) -> IntentKind.SPEND
                focused != null -> if (searches.isSearch(focused, screen)) IntentKind.NAVIGATE else submitted(screen)
                else -> enterUnfocused(screen)
            }
        return ActionIntent(kind, screen.pkg, if (pressed == null) focused else pressed.target)
    }

    private fun enterUnfocused(screen: ScreenSnapshot): IntentKind {
        val fields = screen.elements.filter(Elements::editable)
        val searches = fields.isNotEmpty() && fields.all { this.searches.isSearch(it, screen) }
        return if (searches) IntentKind.NAVIGATE else submitted(screen)
    }

    /** What Enter that does not search does on [screen]: changes settings in the settings app, else sends. */
    private fun submitted(screen: ScreenSnapshot): IntentKind =
        if (screen.pkg == Pages.SETTINGS) IntentKind.SETTINGS else IntentKind.OUTWARD
}

/** An explicit ref can name a layout. Hand off if any field inside it requires the user. */
private fun Fields.typingClass(
    target: UiElement,
    screen: ScreenSnapshot,
): FieldClass {
    val own = classify(target, screen)
    if (Elements.editable(target) || own in Fields.HAND_OFF) return own
    val index = ScreenIndex.of(screen)
    return index.editables
        .asSequence()
        .filter { target in index.ancestors(it) }
        .map { classify(it, screen) }
        .firstOrNull { it in Fields.HAND_OFF } ?: own
}

/** Roles that set a value when scrolled. */
private val ADJUSTERS = setOf(ElementRole.PICKER, ElementRole.PROGRESS)

/** Roles that set a value when swiped from. */
private val SETTERS =
    setOf(ElementRole.PROGRESS, ElementRole.PICKER, ElementRole.SWITCH, ElementRole.CHECKBOX, ElementRole.RADIO)

/**
 * What a swipe from [start] does as a swipe, and on what: the most severe of what it does from
 * each element its down may go to ([Assessment.reached]), the one a tap there activates first
 * among equals, then the smallest; NAVIGATE on that one when it does nothing more.
 */
private fun asSwipe(
    start: Assessment,
    sideways: Boolean,
    screen: ScreenSnapshot,
    tuning: PolicyTuning,
): Pair<IntentKind, UiElement?> {
    var kind = IntentKind.NAVIGATE
    var element = start.target
    for (candidate in listOfNotNull(start.target) + start.candidates) {
        val swiped = swipedFrom(candidate, sideways, screen, tuning)
        if (severity(swiped) > severity(kind)) {
            kind = swiped
            element = candidate
        }
    }
    return kind to element
}

/** What a swipe from [element] does as a swipe: sets a value in the settings app, deletes a row, or navigates. */
private fun swipedFrom(
    element: UiElement,
    sideways: Boolean,
    screen: ScreenSnapshot,
    tuning: PolicyTuning,
): IntentKind =
    when {
        screen.pkg == Pages.SETTINGS && element.role in SETTERS -> IntentKind.SETTINGS
        sideways && rowLike(element, screen, tuning) -> IntentKind.DELETE
        else -> IntentKind.NAVIGATE
    }

/** A list row: clickable, at least [PolicyTuning.rowMinWidth] wide, and not in a carousel. */
private fun rowLike(
    element: UiElement,
    screen: ScreenSnapshot,
    tuning: PolicyTuning,
): Boolean {
    val b = element.bounds
    val inCarousel =
        screen.elements.any {
            ElementState.SCROLLABLE in it.states && Geometry.inside(b, it.bounds) &&
                it.bounds.bottom - it.bounds.top < tuning.carouselMax
        }
    return Elements.clickable(element) && b.right - b.left >= tuning.rowMinWidth && !inCarousel
}
