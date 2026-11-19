package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.helper.FakeHelperCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Two changes of one package's sound on a [HeldDisplay] from two threads, the second made while
 * the helper is still setting the first: what the display records is what the helper did last
 * (WP14 r2 N-3).
 */
@RunWith(AndroidJUnit4::class)
class HeldDisplayOrderTest {
    /** One race: [before] on a fresh display, then [first]; [second] starts while the helper makes [during]. */
    private class Race(
        val name: String,
        val before: HeldDisplay.() -> Unit,
        val first: HeldDisplay.() -> Unit,
        val during: String,
        val second: HeldDisplay.() -> Unit,
    )

    /**
     * Runs [race]: while the helper makes its call [Race.during], [Race.second] starts on another
     * thread, and the first waits a while for it to end (it cannot while the first holds the
     * display). The helper's last word on com.mail, and what the display remembers of it.
     */
    private fun run(race: Race): String {
        val helper = FakeHelperCore()
        val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
        held.apply(race.before)
        val secondDone = CountDownLatch(1)
        var second: Thread? = null
        helper.onCall = { call ->
            if (call == race.during && second == null) {
                second =
                    thread(name = "second") {
                        held.apply(race.second)
                        secondDone.countDown()
                    }
                secondDone.await(SECOND_WAIT_MS, TimeUnit.MILLISECONDS)
            }
        }
        held.apply(race.first)
        val other = checkNotNull(second) { "${race.name}: the helper was not asked '${race.during}'" }
        other.join(JOIN_MS)
        assertFalse("${race.name}: the second change did not end", other.isAlive)
        return "${race.name}: helper ${helper.muted[MAIL]}, muted for the task ${held.mutes()}, " +
            "maybe muted ${held.maybeMuted()}"
    }

    @Test
    fun theDisplayRecordsWhatTheHelperDidLast() {
        val races =
            listOf(
                Race("forgotten while muted", {}, { mute(MAIL) }, "setAudioMuted $MAIL true", { forget(MAIL) }),
                Race(
                    "muted while forgotten",
                    { mute(MAIL) },
                    { forget(MAIL) },
                    "setAudioMuted $MAIL false",
                    { mute(MAIL) },
                ),
                Race(
                    "forgotten while all are muted again",
                    {
                        mute(MAIL)
                        setAll(muted = false)
                    },
                    { setAll(muted = true) },
                    "setAudioMuted $MAIL true",
                    { forget(MAIL) },
                ),
            )

        assertEquals(
            listOf(
                "forgotten while muted: helper false, muted for the task [], maybe muted []",
                "muted while forgotten: helper true, muted for the task [$MAIL], maybe muted [$MAIL]",
                "forgotten while all are muted again: helper false, muted for the task [], maybe muted []",
            ),
            races.map(::run),
        )
    }

    private companion object {
        const val AGENT = 11
        const val MAIL = "com.mail"

        /** Long enough for an unguarded second change to end; one that waits for the first takes this long. */
        const val SECOND_WAIT_MS = 500L
        const val JOIN_MS = 10_000L
    }
}
