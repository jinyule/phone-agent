package dev.phoneagent.eval.remote

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.tool.ToolCall

/**
 * The computer's policy in mode A: every call is allowed here, because every
 * phone tool call is judged again on the phone, in the computer's task there, by the product's
 * PolicyEngine (iron rule 3). The computer's loop has no screen and its tools are the phone's
 * (`end_not_done` aside), so nothing it allows here acts on its own. Only mode A's assembly
 * ([remoteSetup]) uses it; `EvalPackageDependencyTest` keeps it in this package.
 */
internal object PassThroughPolicy : PolicyEngine {
    override fun evaluate(
        call: ToolCall,
        intent: ActionIntent,
        ctx: PolicyContext,
    ): Verdict = Verdict.Allow
}
