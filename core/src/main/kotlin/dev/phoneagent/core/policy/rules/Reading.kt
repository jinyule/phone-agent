package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement

/**
 * How the policy reads screens, built once from [tuning] and shared by the lexicon, the resolver
 * and the engine, so all three see the same words, pages, fields and risks.
 */
internal class Reading(
    val tuning: PolicyTuning,
) {
    val lexicon: Lexicon = Lexicon(tuning)
    val amounts: Amounts = Amounts(tuning)
    val pages: Pages = Pages(tuning, amounts)
    val settings: SettingsPages = SettingsPages(tuning, pages)
    val fields: Fields = Fields(tuning, lexicon, pages)
    val controls: Controls = Controls(lexicon, pages, settings, fields)
    val risks: Risks = Risks(controls, tuning.unknownReachCells)
    val searches: Searches = Searches(lexicon, fields, risks)

    /**
     * What a spend is about (policy-rules.md §4); the resolver puts its money on the intent and the
     * engine reads it again on the re-check, so an unclear amount is never taken as unchanged.
     * `request_confirmation` states its own amount when it gives one; otherwise the label of the
     * control acted on and the screen decide. Not a spend: [Price.Absent].
     */
    fun price(
        step: Step,
        intent: ActionIntent,
        screen: ScreenSnapshot?,
    ): Price {
        val stated = (step as? Step.Confirmation)?.amount
        return when {
            intent.kind != IntentKind.SPEND -> Price.Absent
            stated != null -> Price.Known(stated)
            screen != null && !readable(screen) -> Price.Unclear
            else -> amounts.forSpend(label(intent, screen), screen)
        }
    }

    /**
     * Whether [screen] is within the limits of [tuning] (policy-rules.md §8): no more elements
     * and OCR lines, characters of text and levels of tree than allowed, and no cycle. Reading a
     * screen within them looks its elements up in [ScreenIndex] rather than comparing them in pairs
     * or walking ancestors again, so the limits bound its cost; a screen beyond them is not read
     * at all, and what depends on it is treated as unknown.
     */
    fun readable(screen: ScreenSnapshot): Boolean {
        if (screen.elements.size + screen.ocr.orEmpty().size > tuning.maxElements) return false
        val index = ScreenIndex.of(screen)
        return index.textLength <= tuning.maxScreenText && index.depth <= tuning.maxDepth
    }

    /**
     * [swipe] ends within the slop of where it starts ([PressRules.withinSlop] by
     * [PolicyTuning.press], on the display [screen] was read from): a tap or a long press, refused
     * as a swipe on any screen. Without a screen, or one that does not say how its display takes
     * touches, the slop is [PolicyTuning.pressSlop].
     */
    fun inPlace(
        swipe: Step.Swipe,
        screen: ScreenSnapshot?,
    ): Boolean = swipe.gesture().let { tuning.press.withinSlop(it.from, it.to, screen?.touch) }

    /**
     * Every press the device may make of [swipe] on [screen] ([PressRules.presses] by
     * [PolicyTuning.press], on the display [screen] was read from, [ScreenSnapshot.touch] and
     * [ScreenSnapshot.surface]); empty when it can only be a swipe. Each went down on what a touch of
     * that kind at its start may reach, as a tap there is judged ([Risks.at]): the controls there,
     * or the smallest element there when none is one, since views that take touches without saying
     * so (a touch listener, a WebView) are not told apart from text. Where nothing is, only staying
     * within the slop makes a press.
     */
    fun presses(
        swipe: Step.Swipe,
        screen: ScreenSnapshot,
    ): Set<Press> =
        tuning.press.presses(swipe.gesture(), screen.touch, screen.surface.kind) { press ->
            risks.at(swipe.from, press == Press.LONG, screen).candidates.map(UiElement::bounds)
        }

    /** The label of the control [intent] acts on, or "" when there is none. */
    private fun label(
        intent: ActionIntent,
        screen: ScreenSnapshot?,
    ): String {
        val target = intent.target
        return if (screen == null || target == null) "" else Elements.label(target, screen)
    }
}
