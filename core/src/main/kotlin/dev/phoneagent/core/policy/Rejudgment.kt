package dev.phoneagent.core.policy

import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall

/**
 * A call judged again on the display as the screen port read it for the action ([rejudge]): the
 * [intent] it resolves to there and the [verdict]. The call is made only on [Verdict.Allow].
 */
public data class Rejudgment(
    val intent: ActionIntent,
    val verdict: Verdict,
)

/**
 * Judges [call], allowed in [allowedIn], again on [read], the display as the screen port read it
 * for the action, just before it is made (phase1 §3.8 "执行前重新裁定"), where the port found what
 * the action aims at as [match] says. [allowedIn] is the context
 * of the Allow the call runs on: its screen is the one the call was allowed on, its approval the
 * card that Allow was approved on, if any. The call is resolved on [read] with [resolver] and
 * evaluated by [engine] in [allowedIn] with [read] as the screen and, as
 * [PolicyContext.execution], what the call was allowed on: [allowedIn]'s screen and the intent
 * [resolver] gives the call there, with [match]. Pure, as both are.
 */
@Suppress("LongParameterList") // The call, what it is judged on and in, and the two parts that judge it.
public fun rejudge(
    call: ToolCall,
    risk: RiskClass,
    read: ScreenSnapshot,
    match: TouchMatch,
    allowedIn: PolicyContext,
    resolver: IntentResolver,
    engine: PolicyEngine,
): Rejudgment {
    val allowed = ExecutionRead(allowedIn.screen, resolver.resolve(call, risk, allowedIn.screen), match)
    val intent = resolver.resolve(call, risk, read)
    val context = allowedIn.copy(screen = read, execution = allowed)
    return Rejudgment(intent, engine.evaluate(call, intent, context))
}
