package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Hands out access tokens of one process's sign-ins ([ChatGptSessions.secret]): the current one
 * when it is neither rejected nor due, else the outcome of the slot's one renewal, run in [scope].
 */
internal class TokenIssuer(
    private val refresher: Refresher,
    private val clock: WallClock,
    private val scope: CoroutineScope,
    private val limits: SessionLimits,
) {
    suspend fun issued(
        slot: SessionSlot,
        rejected: SecretValue?,
    ): SecretValue {
        val outcome =
            when (val step = slot.state.withLock { step(slot, rejected) }) {
                is Step.Now -> step.outcome
                is Step.Wait -> step.renewal.await()
            }
        return when (outcome) {
            is Outcome.Failed -> throw outcome.failure.error()
            is Outcome.Issued -> if (slot.closing) throw Failure.Fixed.ENDED.error() else outcome.value
        }
    }

    private suspend fun step(
        slot: SessionSlot,
        rejected: SecretValue?,
    ): Step {
        val renewal = slot.renewal
        return when {
            slot.closing -> Step.Now(Outcome.Failed(Failure.Fixed.ENDED))
            renewal != null -> Step.Wait(renewal)
            else -> current(slot, rejected)
        }
    }

    private suspend fun current(
        slot: SessionSlot,
        rejected: SecretValue?,
    ): Step =
        when (val view = slot.loaded()) {
            is View.Failed -> {
                Step.Now(Outcome.Failed(view.failure))
            }

            is View.Present -> {
                when (val record = view.record) {
                    is SessionRecord.SignedIn -> {
                        signedIn(slot, record, rejected)
                    }

                    is SessionRecord.Refreshing -> {
                        slot.setAside(record)
                        Step.Now(Outcome.Failed(Failure.Fixed.ENDED))
                    }

                    is SessionRecord.NeedsSignIn, is SessionRecord.SigningOut, is SessionRecord.SignedOut -> {
                        Step.Now(Outcome.Failed(Failure.Fixed.ENDED))
                    }
                }
            }
        }

    /**
     * Due: [rejected] or the token the API refused ([SessionSlot.refused]) is the current token,
     * the clock is before its issue, or it expires within the margin ([SessionLimits]).
     */
    private fun signedIn(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
        rejected: SecretValue?,
    ): Step {
        val tokens = record.tokens
        val now = clock.nowMs()
        val margin = minOf(limits.renewBefore.inWholeMilliseconds, (tokens.expiresAtMs - tokens.issuedAtMs) / 2)
        val refusedNow = tokens.accessToken == rejected?.value || tokens.accessToken == slot.refused
        val due = refusedNow || now < tokens.issuedAtMs || now >= tokens.expiresAtMs - margin
        return when {
            !tokens.plan -> Step.Now(Outcome.Failed(Failure.Fixed.PLAN))
            due -> Step.Wait(renew(slot, record))
            else -> Step.Now(Outcome.Issued(SecretValue(tokens.accessToken)))
        }
    }

    /**
     * Starts the slot's one renewal, which spends a refusal ([SessionSlot.refused]); called holding
     * [SessionSlot.state], which also orders its settling after this.
     */
    private fun renew(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
    ): Deferred<Outcome> {
        slot.refused = null
        val renewal =
            scope.async {
                var settled = false
                try {
                    val refreshed = refresher.refreshed(slot, record)
                    slot.state.withLock { settle(slot, refreshed).also { settled = true } }
                } finally {
                    withContext(NonCancellable) {
                        slot.state.withLock {
                            // Stopped part way (a failure or cancellation): what is on disk is read again.
                            if (!settled) slot.cached = null
                            slot.renewal = null
                        }
                    }
                }
            }
        slot.renewal = renewal
        return renewal
    }

    private suspend fun settle(
        slot: SessionSlot,
        refreshed: Refreshed,
    ): Outcome =
        when (refreshed) {
            is Refreshed.NotStarted -> {
                slot.cached = null
                Outcome.Failed(Failure.Fixed.STORAGE)
            }

            is Refreshed.Kept -> {
                slot.saved(refreshed.record, attempts = 1)
                Outcome.Failed(refreshed.failure)
            }

            is Refreshed.Ended -> {
                slot.saved(refreshed.record, attempts = 1)
                Outcome.Failed(Failure.Fixed.ENDED)
            }

            is Refreshed.Renewed -> {
                renewed(slot, refreshed.record)
            }
        }

    /**
     * New tokens go out only once they are on disk, only with plan use, and only while still
     * usable on the clock once saved: a write that took past their expiry hands out nothing.
     */
    private suspend fun renewed(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
    ): Outcome =
        when {
            !slot.saved(record, limits.saveAttempts) -> Outcome.Failed(Failure.Fixed.STORAGE)
            !record.tokens.plan -> Outcome.Failed(Failure.Fixed.PLAN)
            !record.tokens.usableAt(clock.nowMs()) -> Outcome.Failed(Failure.Fixed.LATE)
            else -> Outcome.Issued(SecretValue(record.tokens.accessToken))
        }
}

/** Whether these tokens may be used at [nowMs]: not before their issue, and before they expire. */
private fun TokenSet.usableAt(nowMs: Long): Boolean = nowMs >= issuedAtMs && nowMs < expiresAtMs

/** What [TokenIssuer.issued] does next: hand out or fail [Now], or [Wait] on the renewal. */
private sealed interface Step {
    class Now(
        val outcome: Outcome,
    ) : Step

    class Wait(
        val renewal: Deferred<Outcome>,
    ) : Step
}
