package dev.phoneagent.core.agent

import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rejudge
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.session.PolicyRejudged
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The runtime's answer to `ScreenPort.act`'s check for [call], which runs on the Allow recorded at
 * [verdictSeq], judged in [allowedIn] (phase1 §3.8 "执行前重新裁定"): the port's read is judged
 * again by the loop's resolver and policy ([rejudge]), in that context, with the read as the
 * screen and how the port found the action's aim on it. The judgment is recorded as
 * `policy/rejudged` before the port gets the answer, `true` only on Allow. A stop or timeout that
 * comes while that record is written does not cut the write short (the log appends under
 * NonCancellable); the cancellation is then thrown instead of any answer, so the action is not
 * made, as when it comes while `tool/started` is written. [allowedIn] was derived from the log up
 * to that Allow, so the call's own start changes nothing of it, and neither does an earlier action
 * of the same call.
 */
internal class Rejudge(
    private val loop: LoopContext,
    private val call: ToolCall,
    private val tool: Tool,
    private val verdictSeq: Long,
    private val allowedIn: PolicyContext,
) : ActionCheck {
    override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

    override suspend fun proceed(
        read: ScreenSnapshot,
        match: TouchMatch,
    ): Boolean {
        val setup = loop.setup
        val judged = rejudge(call, tool.risk, read, match, allowedIn, setup.intents, setup.policy)
        loop.log.append(PolicyRejudged(call.id, verdictSeq, read, match, judged.intent, judged.verdict))
        currentCoroutineContext().ensureActive()
        return judged.verdict == Verdict.Allow
    }
}
