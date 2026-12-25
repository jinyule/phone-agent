package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.tool.ToolCall

/**
 * The phase1 §6 matrix, in the order of policy-rules.md §6:
 * 1. calls the policy cannot check are refused; `request_confirmation` always asks; back and home
 *    always run; screen actions without a screen, taps, typing and scrolling planned on another
 *    snapshot than the current one (except on the re-check), apps named other than by package and
 *    links of other schemes are refused;
 * 2. hard refusals, then hand-offs ([HardRules]);
 * 3. confirmations by kind and level (SPEND at every level, refused when unattended), and at
 *    every level for a call that may send on a screen it cannot be bound on ([Cards.unbound]);
 * 4. everything else runs.
 *
 * The re-check ([PolicyContext.approved] set) is its own branch after step 2: whatever the level
 * and the history ask now, the card for the call on the fresh screen is built (from the kind when
 * the level would not ask) and runs only when it equals the approved card as a whole, its
 * amount is not unclear and it does and sends the same as on the screen the card was asked on
 * ([Cards.asApproved]); otherwise the user is asked again.
 *
 * At execution ([PolicyContext.execution] set, the screen being the port's read for the action)
 * the call is judged as any other, but the step's screen is not checked against it, and a risky
 * kind the level lets through without an approval runs only as it was allowed: of the same kind,
 * and with the card that kind asks for and what it does and sends ([Cards.sameCall]) equal on both screens;
 * otherwise it is refused
 * ([Refusal.CHANGED_AT_EXECUTION]; its hint does not reach the model, as the action is then not made
 * and the screen port says so). A touch the port found only once digits were left out runs only
 * as a plain READ or NAVIGATE ([Refusal.CHANGED_DIGITS]).
 */
internal class RulesEngine(
    private val hard: HardRules,
    private val cards: Cards,
    private val reading: Reading,
) : PolicyEngine {
    override fun evaluate(
        call: ToolCall,
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Verdict {
        val step = Steps.parse(call)
        return gate(call, step, intent, ctx)
            ?: hard.refusal(step, intent, ctx.screen)
            ?: hard.handOff(step, intent, ctx.screen)
            ?: looseMatch(intent, ctx)?.verdict()
            ?: confirmation(call, step, intent, ctx)
            ?: cards.unchanged(call, step, intent, ctx)?.verdict()
            ?: Verdict.Allow
    }

    private fun gate(
        call: ToolCall,
        step: Step,
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Verdict? =
        when {
            step == Step.Malformed -> Refusal.UNRESOLVED.verdict()
            step == Step.Unknown && intent.kind != IntentKind.READ -> Refusal.UNKNOWN_TOOL.verdict()
            step is Step.Confirmation -> confirm(cards.requested(call, step, intent), step, intent, ctx)
            step is Step.Key && step.key != SystemKey.ENTER -> Verdict.Allow
            step is Step.Swipe && reading.inPlace(step, ctx.screen) -> Refusal.SWIPE_IN_PLACE.verdict()
            step is ScreenStep -> screenGate(step, ctx)?.verdict()
            step is Step.Launch -> launchGate(step)?.verdict()
            else -> null
        }

    /**
     * A screen action needs a screen; a step that names one ([PlannedStep]: by ref, by point or
     * with no target) must name that one. On the re-check the screen is the fresh one, and at
     * execution the port's read; the step still names the one it was planned on.
     */
    private fun screenGate(
        step: ScreenStep,
        ctx: PolicyContext,
    ): Refusal? {
        val screen = ctx.screen
        return when {
            screen == null -> Refusal.NO_SCREEN
            step is PlannedStep && ctx.plans() && step.screen != screen.id.value -> Refusal.STALE_SCREEN
            else -> null
        }
    }

    /** `app` must be a package name (looked up with `phone_apps`); links only of `LaunchTarget.Link.SCHEMES`. */
    private fun launchGate(step: Step.Launch): Refusal? =
        when {
            step.link -> Refusal.LINK_SCHEME.takeUnless { Launches.linkAllowed(step.target) }
            else -> Refusal.LAUNCH_PACKAGE.takeUnless { Text.isPackage(step.target) }
        }

    private fun confirmation(
        call: ToolCall,
        step: Step,
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Verdict? {
        val approved = ctx.approved
        return if (approved ==
            null
        ) {
            ask(call, step, intent, reason(intent, ctx) ?: cards.unbound(step, intent, ctx), ctx)
        } else {
            recheck(call, step, intent, ctx, approved)
        }
    }

    /**
     * The re-check: the reason the level gives now, else the one the kind gives, else the one a
     * send that cannot be bound asks for ([Cards.unbound]), so a call the level would no longer
     * ask about is still compared. A call that now has no reason to ask at all is not the call the
     * user approved: asked again with the approved reason, never let through. Nor is a call by ref
     * whose element the fresh screen does not hold ([Cards.lost]): whatever card it gets there
     * (one built anew, a title that happens to match), the call names nothing there and is asked
     * again with the approved reason. Asked again, the card is shown as [Cards.again] says, once
     * the verdict is decided.
     */
    private fun recheck(
        call: ToolCall,
        step: Step,
        intent: ActionIntent,
        ctx: PolicyContext,
        approved: ConfirmCard,
    ): Verdict {
        val verdict =
            ask(
                call,
                step,
                intent,
                reason(intent, ctx) ?: KIND_REASONS[intent.kind] ?: cards.unbound(step, intent, ctx),
                ctx,
            )
                ?: Verdict.Confirm(cards.forCall(call, step, intent, approved.reason, ctx.screen))
        val held =
            if (verdict == Verdict.Allow && cards.lost(step, ctx.screen)) {
                Verdict.Confirm(cards.forCall(call, step, intent, approved.reason, ctx.screen))
            } else {
                verdict
            }
        return if (held is Verdict.Confirm) {
            Verdict.Confirm(cards.again(held.card, call, step, intent, ctx))
        } else {
            held
        }
    }

    private fun ask(
        call: ToolCall,
        step: Step,
        intent: ActionIntent,
        reason: ConfirmReason?,
        ctx: PolicyContext,
    ): Verdict? =
        when {
            reason == null -> null
            reason == ConfirmReason.SPEND && ctx.unattended -> Refusal.SPEND_UNATTENDED.verdict()
            else -> confirm(cards.forCall(call, step, intent, reason, ctx.screen), step, intent, ctx)
        }

    /**
     * Asks for [card], unless it equals the card the user just approved, its amount is not unclear
     * and the call does and sends the same as when it was approved ([Cards.asApproved]).
     */
    private fun confirm(
        card: ConfirmCard,
        step: Step,
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Verdict =
        if (ctx.approved == card &&
            reading.price(step, intent, ctx.screen) != Price.Unclear &&
            cards.asApproved(step, intent, ctx)
        ) {
            Verdict.Allow
        } else {
            Verdict.Confirm(card)
        }

    /** Why the user must confirm, or `null` (the level-dependent rows of the matrix). */
    private fun reason(
        intent: ActionIntent,
        ctx: PolicyContext,
    ): ConfirmReason? {
        val guarded = ctx.level != SecurityLevel.AUTONOMOUS
        return when {
            intent.kind == IntentKind.SPEND -> ConfirmReason.SPEND
            intent.kind == IntentKind.OUTWARD && outwardAsks(intent, ctx) -> ConfirmReason.OUTWARD
            intent.kind == IntentKind.DELETE && guarded -> ConfirmReason.DELETE
            intent.kind == IntentKind.SETTINGS && guarded -> ConfirmReason.SETTINGS
            firstInApp(intent, ctx) -> ConfirmReason.FIRST_IN_APP
            else -> null
        }
    }

    /** 谨慎: every outward action; 标准: the first one per app in this task; 自主: none. */
    private fun outwardAsks(
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Boolean =
        ctx.level == SecurityLevel.CAUTIOUS ||
            (ctx.level == SecurityLevel.STANDARD && !listed(intent.pkg, ctx.outwardConfirmedPackages))

    /** 谨慎 only: the first non-read action in an app during this task. */
    private fun firstInApp(
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Boolean =
        ctx.level == SecurityLevel.CAUTIOUS &&
            intent.kind != IntentKind.READ &&
            intent.pkg != null &&
            !listed(intent.pkg, ctx.operatedPackages)
}

/**
 * A call that may send on a screen it cannot be bound on ([Binding.Unknown]) asks whatever the
 * level and the history ask: for the confirmation its kind asks for, else OUTWARD. `null`
 * otherwise.
 */
private fun Cards.unbound(
    step: Step,
    intent: ActionIntent,
    ctx: PolicyContext,
): ConfirmReason? =
    if (binding(step, intent, ctx.screen) is Binding.Unknown) {
        KIND_REASONS[intent.kind] ?: ConfirmReason.OUTWARD
    } else {
        null
    }

/**
 * Whether [step], a call of the same kind on both reads, does and sends the same on [now] as on
 * [before]: by what the port read of the two screens ([Cards.readAlike]), and with what it sends
 * bound alike ([Cards.binding], [sameSend]).
 */
private fun Cards.sameCall(
    step: Step,
    before: JudgedRead,
    now: JudgedRead,
    approved: Boolean,
): Boolean =
    readAlike(step, before.screen, now.screen) &&
        sameSend(binding(step, before.intent, before.screen), binding(step, now.intent, now.screen), approved)

/**
 * Whether [step] does and sends now what it did on the screen it was approved for ([sameCall]):
 * at execution the port's read against the screen the call's Allow was judged on (S', where the
 * approved card was found again), on the re-check S' against the screen the card was asked on
 * ([PolicyContext.approvedOn]). Without that screen, only a call that sends nothing.
 */
private fun Cards.asApproved(
    step: Step,
    intent: ActionIntent,
    ctx: PolicyContext,
): Boolean {
    val execution = ctx.execution
    val before = if (execution != null) JudgedRead(execution.judged, execution.intent) else ctx.approvedOn
    return if (before == null) {
        binding(step, intent, ctx.screen) == Binding.None
    } else {
        sameCall(step, before, JudgedRead(ctx.screen, intent), approved = true)
    }
}

/**
 * At execution without an approval, a risky kind ([KIND_REASONS]) that would run: the refusal when
 * the call does not run as it was allowed, of another kind, with another card for its kind, or
 * doing or sending something else ([sameCall]) on the port's read than on the screen it was
 * allowed on. `null` otherwise.
 */
private fun Cards.unchanged(
    call: ToolCall,
    step: Step,
    intent: ActionIntent,
    ctx: PolicyContext,
): Refusal? {
    val allowed = ctx.execution ?: return null
    val reason = KIND_REASONS[intent.kind] ?: KIND_REASONS[allowed.intent.kind]
    val same =
        reason == null ||
            (
                allowed.intent.kind == intent.kind &&
                    forCall(call, step, allowed.intent, reason, allowed.judged) ==
                    forCall(call, step, intent, reason, ctx.screen) &&
                    sameCall(
                        step,
                        JudgedRead(allowed.judged, allowed.intent),
                        JudgedRead(ctx.screen, intent),
                        approved = false,
                    )
            )
    return if (same) null else Refusal.CHANGED_AT_EXECUTION
}

/**
 * At execution, a touch the screen port found only with the digits of its window's labels left out
 * ([TouchMatch.DIGITS_ONLY]: a clock ticked there) runs only without an approval and as a READ or a
 * NAVIGATE: the refusal otherwise. What else changed in those labels is then left to the kind.
 */
private fun looseMatch(
    intent: ActionIntent,
    ctx: PolicyContext,
): Refusal? {
    val loose = ctx.execution?.match == TouchMatch.DIGITS_ONLY
    val plain = ctx.approved == null && intent.kind in LOOSE_KINDS
    return if (loose && !plain) Refusal.CHANGED_DIGITS else null
}

/** The kinds a touch found only with digits left out may run as ([looseMatch]). */
private val LOOSE_KINDS = setOf(IntentKind.READ, IntentKind.NAVIGATE)

/** Whether the call is judged on the screen it names: neither on the re-check nor at execution. */
private fun PolicyContext.plans(): Boolean = approved == null && execution == null

/** The confirmation each risky kind asks for when the level does not ask. */
private val KIND_REASONS =
    mapOf(
        IntentKind.SPEND to ConfirmReason.SPEND,
        IntentKind.OUTWARD to ConfirmReason.OUTWARD,
        IntentKind.DELETE to ConfirmReason.DELETE,
        IntentKind.SETTINGS to ConfirmReason.SETTINGS,
    )

/** [pkg] is in [packages]; package names compare case-insensitively. */
private fun listed(
    pkg: String?,
    packages: Set<String>,
): Boolean = packages.any { it.equals(pkg, ignoreCase = true) }
