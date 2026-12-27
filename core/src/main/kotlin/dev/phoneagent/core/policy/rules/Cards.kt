package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.ToolCall

/**
 * Confirmation cards (policy-rules.md §6.3). A card is a pure function of the call, its intent
 * and the screen, so evaluating the same call on an unchanged screen gives an equal card: only
 * that equality lets an approval through on the re-check (`PolicyContext.approved`). A card the
 * re-check asks again with is shown as [again] says, after the verdict is decided.
 */
internal class Cards(
    private val reading: Reading,
) {
    private val intents = ScreenIntents(reading)
    private val bindings = SendBindings(reading)

    /**
     * What [step] sends on [screen] is bound to ([SendBindings]) when it may send there ([sends]:
     * the calls whose card names the conversation and the draft); [Binding.None] otherwise, and
     * for a step that is not on the screen.
     */
    fun binding(
        step: Step,
        intent: ActionIntent,
        screen: ScreenSnapshot?,
    ): Binding =
        if (step is ScreenStep && screen != null && sends(step, intent, screen)) {
            bindings.of(step, intent, screen)
        } else {
            Binding.None
        }

    /**
     * Whether [step] does the same on [before] and [now] going by what the port read of them: in a
     * window read in part ([ScreenSnapshot.partialWindows]) a call is judged by what may be missing
     * too, so a send that was read and one that may only be missing get the same kind and card. Taken
     * as read whole, both must agree on kind, whether they send, target label and field class.
     * A send card may name only the conversation, hiding a change of control. No extra comparison
     * is made when neither screen has such a window.
     */
    fun readAlike(
        step: Step,
        before: ScreenSnapshot?,
        now: ScreenSnapshot?,
    ): Boolean {
        val asRead = { screen: ScreenSnapshot? ->
            if (step is ScreenStep && screen != null) intents.asRead(step, screen) else null
        }
        return listOfNotNull(before, now).all { it.partialWindows.isEmpty() } || asRead(before) == asRead(now)
    }

    /**
     * The card for [call] asked for [reason]. The action is the model's `reason` (user's language).
     * When the call may send something ([sends]), the target is the conversation title (the
     * recipient): the headings of the window the send is bound in ([SendBindings.anchor]) and of
     * each window under it, each text once ([Pages.title]), followed by the label of the
     * control in brackets when the call is asked about for something else ("张三（发送并删除原图）");
     * else the label alone. The content is what the field will hold after typing (with `append`, its
     * current text followed by the typed text), or the draft a tap or Enter that may send sends,
     * masked. It is marked unverifiable when the call may send on a screen it cannot be bound on
     * ([Binding.Unknown]).
     */
    fun forCall(
        call: ToolCall,
        step: Step,
        intent: ActionIntent,
        reason: ConfirmReason,
        screen: ScreenSnapshot?,
    ): ConfirmCard {
        val target = intent.target
        val label = if (screen == null || target == null) "" else Elements.label(target, screen)
        val sends = screen != null && sends(step, intent, screen)
        val title = if (sends) reading.pages.title(screen, bindings.anchor(step, intent, screen)?.window) else null
        val content = if (step is Step.Type) typed(step, intent) else draft(step, sends, screen)
        return ConfirmCard(
            callId = call.id,
            reason = reason,
            action = call.reason,
            target = target(title, label, intent).takeIf(String::isNotBlank),
            content = content?.let { Masking.mask(it, intent.fieldClass) },
            amount = intent.amount,
            pkg = intent.pkg,
            unverifiable = binding(step, intent, screen) is Binding.Unknown,
        )
    }

    /**
     * The card the re-check in [ctx] asks again with ([card], built on the fresh screen,
     * [PolicyContext.screen]), as the user is shown it. A call by ref names an element of the
     * screen it was planned on; the screen port numbers an element anew when what pairs it changed
     * (a label outside the lists of its window, phase1 §3.3), so the ref may not be on the fresh
     * screen, and [card] then names nothing the call acts on: no recipient, no draft. Then the
     * element the ref named on the screen [card]'s approval was asked on
     * ([PolicyContext.approvedOn]) is paired on the fresh screen ([Elements.paired]), and the card
     * is the one the call would get naming that element instead, at least of the kind of [intent]
     * (the call's on the fresh screen, raised to its tool's risk class: [raised]), with [card]'s
     * reason; when none pairs, [card] marked unverifiable if the call sent there ([binding]: the
     * recipient and the draft are not known). [card] otherwise, also without that screen. Only
     * what the user is shown changes: the call still names a ref the fresh screen does not hold
     * ([lost]), so the re-check asks again whatever the card, also on the next screen once this
     * one is approved.
     */
    fun again(
        card: ConfirmCard,
        call: ToolCall,
        step: Step,
        intent: ActionIntent,
        ctx: PolicyContext,
    ): ConfirmCard {
        val planned = step as? PlannedStep
        val ref = planned?.ref?.ref
        val screen = ctx.screen
        val asked = ctx.approvedOn
        val unpaired =
            planned == null || ref == null || screen == null || asked?.screen == null ||
                Elements.byRef(screen, ref) != null
        if (unpaired) return card
        val before = asked.screen
        val paired = Elements.byRef(before, ref)?.let { Elements.paired(it, before, screen) }
        val sent = binding(step, asked.intent, before) != Binding.None
        return when {
            paired != null -> rebuilt(card, call, planned.aimedAt(paired.ref), intent, screen, sent)
            sent -> card.copy(unverifiable = true)
            else -> card
        }
    }

    /** [step] names by ref an element [screen] does not hold: one the port numbered anew, or one gone. */
    fun lost(
        step: Step,
        screen: ScreenSnapshot?,
    ): Boolean {
        val ref = (step as? ScreenStep)?.ref?.ref
        return ref != null && screen != null && Elements.byRef(screen, ref) == null
    }

    /**
     * [card] built again for [step] on [screen], as the call would be resolved there at least of the
     * kind of [floor], with [card]'s reason; marked unverifiable when the call [sent] where it was
     * asked but does not send there: whatever the element it is paired with says, the card no
     * longer names what was sent or to whom.
     */
    @Suppress("LongParameterList") // The card asked again, and the call, its floor and its screen.
    private fun rebuilt(
        card: ConfirmCard,
        call: ToolCall,
        step: PlannedStep,
        floor: ActionIntent,
        screen: ScreenSnapshot,
        sent: Boolean,
    ): ConfirmCard {
        val resolved = raised(intents.resolve(step, screen), floor.kind)
        val intent = resolved.copy(amount = reading.price(step, resolved, screen).money)
        val built = forCall(call, step, intent, card.reason, screen)
        val lost = sent && !sends(step, intent, screen)
        return if (lost) built.copy(unverifiable = true) else built
    }

    /**
     * [step] may send something on [screen]: it reaches out, or whatever its intent became (a
     * stricter reading, a declared risk class) it also sends ([ScreenIntents.sends]; on a screen
     * that cannot be read, typing that submits and Enter).
     */
    private fun sends(
        step: Step,
        intent: ActionIntent,
        screen: ScreenSnapshot,
    ): Boolean =
        when {
            intent.kind == IntentKind.OUTWARD -> true
            step !is ScreenStep -> false
            reading.readable(screen) -> intents.sends(step, screen)
            else -> submits(step)
        }

    /** [title] and, for a call asked about for more than sending, what [label] says; [label] without a title. */
    private fun target(
        title: String?,
        label: String,
        intent: ActionIntent,
    ): String =
        when {
            title == null -> label
            intent.kind == IntentKind.OUTWARD || label.isBlank() || label == title -> title
            else -> "$title（$label）"
        }

    private fun typed(
        step: Step.Type,
        intent: ActionIntent,
    ): String = if (step.append) intent.target?.value.orEmpty() + step.text else step.text

    /** What a tap or Enter that [sends] sends: the text in the focused (or only) field. */
    private fun draft(
        step: Step,
        sends: Boolean,
        screen: ScreenSnapshot?,
    ): String? =
        if (screen != null && sends && step is ScreenStep) {
            reading.fields
                .typingTarget(screen)
                ?.value
                ?.takeIf(String::isNotBlank)
        } else {
            null
        }

    /**
     * The card `request_confirmation` asks for, from its own arguments. It has no pkg, so an
     * approval never counts as the per-app outward confirmation (it may only add confirmations).
     */
    fun requested(
        call: ToolCall,
        step: Step.Confirmation,
        intent: ActionIntent,
    ): ConfirmCard =
        ConfirmCard(
            callId = call.id,
            reason = ConfirmReason.REQUESTED_BY_MODEL,
            action = step.action,
            target = step.target?.takeIf(String::isNotBlank),
            content = step.content?.takeIf(String::isNotBlank)?.let { Masking.mask(it, null) },
            amount = intent.amount,
        )
}
