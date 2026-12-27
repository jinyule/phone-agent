package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.UserInteraction
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.tool.StaleQuery
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * `toolPreExecute` with the PolicyEngine as its last, fixed guard (phase1 §3.8, AGENTS §3.3).
 * The interceptor chain runs first; the policy then resolves and judges the recorded call on the
 * newest screen recorded by a call that already has its result, with nothing since that may have
 * changed the screen ([latestSnapshot]), whatever the chain returned, and the stricter verdict
 * wins (Refuse > HandOff > Confirm > Allow; the policy's on a tie), so no interceptor can bypass
 * it. Every policy verdict is logged.
 *
 * An approved card is not enough to run (contracts addendum §8, §14): the runtime always tries to
 * observe a fresh screen S' ([freshScreen]), at the detail of the screen the call was first judged
 * on (its plan screen; with none, the default options), and records it under the call (`screen/snapshot`
 * with its callId, so once the call has its result S' is the screen later calls are judged on,
 * unless the call started a non-READ execution after it or another boundary of [latestSnapshot]
 * followed); the policy then resolves and judges the call again with the card as
 * `PolicyContext.approved`, and the screen and intent of the judgment that asked for it as
 * `PolicyContext.approvedOn`, on S', or on no screen when there is no screen port or the read failed
 * or took longer than [LoopConfig.recheckScreenTimeoutMs]. Whether a call may run
 * without a screen is the policy's decision, never the runtime's. Allow runs it; Refuse and
 * HandOff end as such. A hand-off whose move failed never ran, and the turn goes on: as REFUSED
 * with [LoopTexts.handoffFailed] when handOff returned NOT_TAKEN_BACK or FAILED, as ERROR with it
 * when handOff threw; NOT_TAKEN_BACK then gets where the app is ([notTakenBackNote], added with the
 * call's other notes), and either gets [LoopTexts.screenUnknown] too when no screen was read after
 * the handoff (never, when handOff threw). A new Confirm (the screen changed under the approval) is
 * shown again, at most [LoopConfig.maxReconfirmations] times per call, after which the call is
 * refused and the model told to observe and try again.
 *
 * Just before a card is shown, the first one or one shown again, the screen port is asked whether
 * it would find the action the call makes stale before judging it again ([staleOnScreen]): when it
 * would, the card is not shown, the call does not run, and its result is the stale outcome as the
 * tool tells it. This only ever keeps a call from running: the verdict that asked for the card is
 * recorded first, and whatever the port answers, a call runs only on an Allow.
 *
 * S' is read at the plan screen's detail so that the policy counts elements on S' as the executor
 * counts them on the screen the call names. A tap, typing or scrolling names the plan screen, by
 * ref, by point or with no target alike: the rules refuse, before approval, any screen but the
 * newest recorded one (`call.stale_screen`). The executor finds a ref again among that screen's
 * elements as it was read; a point, or no target, names no element, and what takes a tap at a
 * point is shown at every detail. A swipe or a key names no screen, so the newest screen serves it
 * as well.
 *
 * The screen a call is allowed on ([Ruling.Run.judged]: the one of its first verdict, or the S'
 * of the re-check that allowed it, none when that read failed) goes with it to the screen port
 * (`ScreenPort.act`); it is not recorded, as the log gives it (see `ScreenPort.act`). So does the
 * context of that Allow ([Rejudge]): the port's read for each action of the call is judged in it
 * again before the action is made.
 */
internal class Gate(
    private val loop: LoopContext,
) {
    private val chain =
        loop.setup.interceptors.toolPreExecute
            .chain { Verdict.Allow }

    /** Whether [call] may run now, and on which verdict, or the result standing in for running it. */
    suspend fun check(
        call: ToolCall,
        tool: Tool,
        interaction: UserInteraction,
    ): Ruling {
        val requested = chain.proceed(PreExecuteInput(call, tool))
        val planned = latestSnapshot(loop.log.records())
        val judged = judge(call, tool, planned, Approval(card = null, on = null), requested)
        val read = planned?.let { SnapshotOptions(detail = it.detail) } ?: SnapshotOptions()
        return decided(call, tool, judged, interaction, Rechecks(read, reconfirmed = 0))
    }

    /** Carries out [judged], with the call's [rechecks] so far. */
    private suspend fun decided(
        call: ToolCall,
        tool: Tool,
        judged: Judged,
        interaction: UserInteraction,
        rechecks: Rechecks,
    ): Ruling =
        when (val verdict = judged.verdict) {
            Verdict.Allow -> {
                Ruling.Run(judged.seq, judged.context.screen?.id, Rejudge(loop, call, tool, judged.seq, judged.context))
            }

            is Verdict.Refuse -> {
                refused(verdict.hintForModel)
            }

            is Verdict.HandOff -> {
                Ruling.Answered(handedOff(verdict, interaction))
            }

            is Verdict.Confirm -> {
                val stale = staleOnScreen(call, tool, judged)
                if (stale != null) {
                    Ruling.Answered(stale)
                } else {
                    confirmed(call, tool, verdict, judged, interaction, rechecks)
                }
            }
        }

    /** Shows [verdict]'s card for [call] and carries out the answer. */
    @Suppress("LongParameterList") // decided()'s, the verdict narrowed.
    private suspend fun confirmed(
        call: ToolCall,
        tool: Tool,
        verdict: Verdict.Confirm,
        judged: Judged,
        interaction: UserInteraction,
        rechecks: Rechecks,
    ): Ruling =
        when (interaction.confirm(verdict.card)) {
            ConfirmResult.APPROVED -> recheck(call, tool, Approval(verdict.card, judged), interaction, rechecks)
            ConfirmResult.REJECTED -> refused(loop.texts.rejected)
            ConfirmResult.EXPIRED -> refused(loop.texts.confirmExpired)
            ConfirmResult.UNAVAILABLE -> refused(loop.texts.confirmUnavailable)
        }

    /**
     * Just before [judged]'s card for [call] would be shown: the result standing in for [call] when
     * the screen port would find the action it makes stale before judging it again
     * ([Tool.staleOnScreen], `ScreenPort.staleBeforeCheck` with [judged]'s screen as `judged`), so
     * the user is not asked to approve what would not be made; the call then does not run. `null`,
     * and the card is shown, when it would not, or the port cannot tell: no screen port, an answer
     * slower than [LoopConfig.recheckScreenTimeoutMs], or a question that failed, on an unusable
     * surface or in any other way (a cancellation of the port's own included). Asking only spares
     * the user a card, so its failure costs no more than not asking. Not asked when the task is
     * unattended: nobody is asked then, and the card is refused as unavailable as before. A
     * cancellation of the call goes on.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // However the question fails, it is only unanswered.
    private suspend fun staleOnScreen(
        call: ToolCall,
        tool: Tool,
        judged: Judged,
    ): ToolResult? {
        val port = loop.setup.screen
        if (port == null || loop.unattended) return null
        val allowedOn = judged.context.screen?.id
        val query = StaleQuery { action, on -> port.staleBeforeCheck(action, on, allowedOn) }
        return try {
            withTimeoutOrNull(loop.config.recheckScreenTimeoutMs) { tool.staleOnScreen(call, query) }
        } catch (failure: Exception) {
            // A stop propagates. An unusable surface, or a bug or a timeout of the port's own, tells
            // nothing: the card is shown, as if the port had not been asked.
            if (failure is CancellationException) currentCoroutineContext().ensureActive()
            null
        }
    }

    private suspend fun recheck(
        call: ToolCall,
        tool: Tool,
        approval: Approval,
        interaction: UserInteraction,
        rechecks: Rechecks,
    ): Ruling {
        val screen = freshScreen(loop, call.id, rechecks.read)
        val judged = judge(call, tool, screen, approval, Verdict.Allow)
        val exhausted = judged.verdict is Verdict.Confirm && rechecks.reconfirmed >= loop.config.maxReconfirmations
        return if (exhausted) {
            refused(loop.texts.changedSinceApproval)
        } else {
            decided(
                call,
                tool,
                judged,
                interaction,
                Rechecks(rechecks.read, rechecks.reconfirmed + 1),
            )
        }
    }

    /**
     * What the re-checks of one call share: every S' is read with [read], from the plan screen,
     * and [reconfirmed] confirmations were asked again so far.
     */
    private class Rechecks(
        val read: SnapshotOptions,
        val reconfirmed: Int,
    )

    /**
     * Records the policy's verdict on [call], judged on [screen] with [approval], and returns the
     * stricter of it and [requested] with the record's seq, the context it was judged in and the
     * intent. Allow comes out only when the policy allowed, so [Judged.seq] is then the call's latest
     * verdict, an Allow: the one `tool/started` names.
     */
    private suspend fun judge(
        call: ToolCall,
        tool: Tool,
        screen: ScreenSnapshot?,
        approval: Approval,
        requested: Verdict,
    ): Judged {
        val setup = loop.setup
        val intent = setup.intents.resolve(call, tool.risk, screen)
        val context =
            policyContextOf(loop.log.records(), setup.taskId, screen, approval.card)
                .copy(approvedOn = approval.on?.let { JudgedRead(it.context.screen, it.intent) })
        val verdict = setup.policy.evaluate(call, intent, context)
        val record = loop.log.append(PolicyVerdictRecorded(call.id, context.level, intent, verdict))
        val stricter = if (strictness(requested) > strictness(verdict)) requested else verdict
        return Judged(stricter, record.seq, context, intent)
    }

    private class Judged(
        val verdict: Verdict,
        val seq: Long,
        val context: PolicyContext,
        val intent: ActionIntent,
    )

    /**
     * The [card] the user approved for a call and the judgment that asked for it, [on]; both
     * `null` before any approval.
     */
    private class Approval(
        val card: ConfirmCard?,
        val on: Judged?,
    )

    /**
     * Hands [verdict]'s call off; it never runs. A handOff that throws ([ScreenUnavailableException]:
     * a failed take-back or an unsettled hand-over, where the app is is unknown, `Prompts`) answers
     * the call as ERROR, and the turn goes on: no screen was read after the handoff, so the result
     * gets [LoopTexts.screenUnknown] and the model observes first. A NOT_TAKEN_BACK or FAILED it
     * returns answers the call as REFUSED; the screen note then follows from the look after it.
     */
    private suspend fun handedOff(
        verdict: Verdict.HandOff,
        interaction: UserInteraction,
    ): ToolResult =
        try {
            handedOff(interaction.handOff(verdict.kind, verdict.hint))
        } catch (expected: ScreenUnavailableException) {
            // A failed take-back, not a refusal: the app may be with the user; the screen note follows from the log.
            ToolResult.failure(ToolStatus.ERROR, loop.texts.handoffFailed)
        }

    private fun handedOff(result: HandoffResult): ToolResult =
        when (result) {
            HandoffResult.DONE -> {
                ToolResult.ok(loop.texts.handoffDone)
            }

            HandoffResult.DECLINED -> {
                ToolResult.failure(ToolStatus.REFUSED, loop.texts.handoffDeclined)
            }

            HandoffResult.EXPIRED -> {
                ToolResult.failure(ToolStatus.REFUSED, loop.texts.handoffExpired)
            }

            HandoffResult.UNAVAILABLE -> {
                ToolResult.failure(ToolStatus.REFUSED, loop.texts.handoffUnavailable)
            }

            // The call never ran, however the move failed.
            HandoffResult.FAILED, HandoffResult.NOT_TAKEN_BACK -> {
                ToolResult.failure(ToolStatus.REFUSED, loop.texts.handoffFailed)
            }
        }

    private fun refused(text: String): Ruling = Ruling.Answered(ToolResult.failure(ToolStatus.REFUSED, text))

    private fun strictness(verdict: Verdict): Strictness =
        when (verdict) {
            Verdict.Allow -> Strictness.ALLOW
            is Verdict.Confirm -> Strictness.CONFIRM
            is Verdict.HandOff -> Strictness.HAND_OFF
            is Verdict.Refuse -> Strictness.REFUSE
        }

    /** Verdicts from least to most strict. */
    private enum class Strictness { ALLOW, CONFIRM, HAND_OFF, REFUSE }
}

/** What the [Gate] decided for a call. */
internal sealed interface Ruling {
    /**
     * The call may run, on the Allow recorded at [verdictSeq], judged on the screen [judged]
     * (`null`: none); each action it makes is judged again by [rejudge] before it is made.
     */
    class Run(
        val verdictSeq: Long,
        val judged: SnapshotId?,
        val rejudge: Rejudge,
    ) : Ruling

    /** The call does not run; [result] stands in for it (refused, handed off, or not approved). */
    class Answered(
        val result: ToolResult,
    ) : Ruling
}

/**
 * A screen the runtime reads on its own for call [callId] with [options] (the re-check after its
 * approval, or the look after its handoff), recorded as `screen/snapshot` under [callId], so it is
 * `PolicyContext.screen` once that call has its result. Returns `null`, recording nothing, when
 * there is no screen port, the surface is unusable, or the read takes longer than
 * [LoopConfig.recheckScreenTimeoutMs].
 */
internal suspend fun freshScreen(
    loop: LoopContext,
    callId: ToolCallId,
    options: SnapshotOptions,
): ScreenSnapshot? {
    val port = loop.setup.screen ?: return null
    val screen =
        try {
            withTimeoutOrNull(loop.config.recheckScreenTimeoutMs) { port.snapshot(options) }
        } catch (ignored: ScreenUnavailableException) {
            // An unusable surface is no screen; the policy decides what may run without one.
            null
        }
    screen?.let { loop.log.append(ScreenObserved(callId, it)) }
    return screen
}
