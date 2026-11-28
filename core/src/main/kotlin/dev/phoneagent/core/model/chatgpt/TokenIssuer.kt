package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Hands out access tokens of one process's sign-ins ([ChatGptSessions.secret]): the current one
 * when it is neither rejected nor due, else the outcome of the slot's one renewal, run in [scope].
 * A renewal that keeps the tokens pauses the next ([Pause], on [time]); till then a due token
 * still goes out while it is usable, was not refused and the client was not refused, and a caller
 * that gets none is told what is left of the pause ([waitMs]).
 */
internal class TokenIssuer(
    private val refresher: Refresher,
    private val clock: WallClock,
    private val time: TimeSource.WithComparableMarks,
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
            is Outcome.Issued -> issued(slot, outcome)
            is Outcome.Kept -> kept(slot, outcome, rejected)
        }
    }

    /**
     * The new token, unless a sign-out began or it expired by now ([Failure.Fixed.LATE]): a caller
     * that resumed only after the token's expiry gets nothing, and the next one renews it.
     */
    private fun issued(
        slot: SessionSlot,
        outcome: Outcome.Issued,
    ): SecretValue =
        when {
            slot.closing -> throw Failure.Fixed.ENDED.error()
            clock.nowMs() >= outcome.expiresAtMs -> throw Failure.Fixed.LATE.error()
            else -> outcome.value
        }

    /**
     * The kept token, unless a sign-out began, it is the one the caller had [rejected], or it
     * expired by now: the renewal's failure then, naming what is left of the pause.
     */
    private fun kept(
        slot: SessionSlot,
        outcome: Outcome.Kept,
        rejected: SecretValue?,
    ): SecretValue {
        val value = outcome.value
        return when {
            slot.closing -> {
                throw Failure.Fixed.ENDED.error()
            }

            value == null || value.value == rejected?.value || clock.nowMs() >= outcome.expiresAtMs -> {
                throw outcome.failure.error(waitMs(outcome.until - time.markNow()))
            }

            else -> {
                value
            }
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
     * the clock is before its issue, or it expires within the margin ([SessionLimits]). A due token
     * is renewed unless the slot's [Pause] for it holds. While a pause after a client refusal
     * ([Failure.Fixed.CLIENT]) holds, the token goes out to no one, due or not.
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
        val pause = slot.pause?.takeIf { it.token == tokens.accessToken && it.until.hasNotPassedNow() }
        return when {
            !tokens.plan -> Step.Now(Outcome.Failed(Failure.Fixed.PLAN))
            pause != null && pause.failure == Failure.Fixed.CLIENT -> Step.Now(kept(slot, tokens, pause))
            !due -> Step.Now(Outcome.Issued(SecretValue(tokens.accessToken), tokens.expiresAtMs))
            pause == null -> Step.Wait(renew(slot, record))
            else -> Step.Now(kept(slot, tokens, pause))
        }
    }

    /**
     * What keeping [tokens] during [pause] comes to: the current token may still go out while it
     * is usable, unless the API refused it ([SessionSlot.refused]) or the token endpoint refused
     * the client ([Failure.Fixed.CLIENT]: its tokens are not used until a renewal goes through).
     */
    private fun kept(
        slot: SessionSlot,
        tokens: TokenSet,
        pause: Pause,
    ): Outcome.Kept {
        val usable =
            pause.failure != Failure.Fixed.CLIENT &&
                tokens.accessToken != slot.refused &&
                tokens.usableAt(clock.nowMs())
        val value = if (usable) SecretValue(tokens.accessToken) else null
        return Outcome.Kept(value, tokens.expiresAtMs, pause.failure, pause.until)
    }

    /**
     * Starts the slot's one renewal; called holding [SessionSlot.state], which also orders its
     * settling after this.
     */
    private fun renew(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
    ): Deferred<Outcome> {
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
                // A write that fails leaves the vault as it was: the cached record still is what is on
                // disk, so a refusal of its token still counts.
                Outcome.Failed(Failure.Fixed.STORAGE)
            }

            is Refreshed.Kept -> {
                val tokens = refreshed.record.tokens
                val pause = Pause(tokens.accessToken, time.markNow() + paused(refreshed.failure), refreshed.failure)
                slot.pause = pause
                if (slot.saved(refreshed.record, attempts = 1)) {
                    kept(slot, tokens, pause)
                } else {
                    // Not on disk yet: nothing goes out, but the pause holds all the same.
                    Outcome.Kept(null, tokens.expiresAtMs, pause.failure, pause.until)
                }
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
    ): Outcome {
        slot.refused = null
        return when {
            !slot.saved(record, limits.saveAttempts) -> Outcome.Failed(Failure.Fixed.STORAGE)
            !record.tokens.plan -> Outcome.Failed(Failure.Fixed.PLAN)
            !record.tokens.usableAt(clock.nowMs()) -> Outcome.Failed(Failure.Fixed.LATE)
            else -> Outcome.Issued(SecretValue(record.tokens.accessToken), record.tokens.expiresAtMs)
        }
    }

    /**
     * How long no renewal starts after one that kept the tokens: [SessionLimits.renewRetry], or what
     * a 429 asked, kept within [SessionLimits.renewRetry] to [SessionLimits.renewRetryMax].
     */
    private fun paused(failure: Failure): Duration {
        val asked = if (failure is Failure.RateLimited) failure.retryAfterMs else null
        return if (asked == null) {
            limits.renewRetry
        } else {
            asked.milliseconds.coerceIn(limits.renewRetry, limits.renewRetryMax)
        }
    }
}

/**
 * [left] in whole milliseconds, rounded up, so that a retry after it finds the pause over; none
 * left is 0.
 */
internal fun waitMs(left: Duration): Long {
    val whole = left.inWholeMilliseconds
    return when {
        !left.isPositive() -> 0
        whole.milliseconds < left -> whole + 1
        else -> whole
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
