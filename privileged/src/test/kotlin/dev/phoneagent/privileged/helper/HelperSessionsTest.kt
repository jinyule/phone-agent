package dev.phoneagent.privileged.helper

import android.os.Handler
import android.os.Looper
import dev.phoneagent.privileged.handoff.HandoffBundles.Reply
import dev.phoneagent.privileged.helper.HelperLifecycle.Event
import dev.phoneagent.privileged.helper.HelperLifecycle.Outcome
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** An accepted handoff begins a session whose app process is watched, so the helper acts on its death. */
@RunWith(RobolectricTestRunner::class)
class HelperSessionsTest {
    private val died = mutableListOf<Int>()
    private val sessions = HelperSessions { died += it }

    @Test
    fun eachAcceptedHandoffIsTheNextSessionAndItsProcessIsWatched() {
        val first = FakeAppToken()
        val second = FakeAppToken()

        val outcomes = listOf(sessions.begin(Reply.Accepted(NEXT, first)), sessions.begin(Reply.Accepted(LAST, second)))
        first.end()
        val afterTheFirst = died.toList()
        second.end()

        assertEquals(listOf(Outcome.Accepted(1, NEXT), Outcome.Accepted(2, LAST)), outcomes)
        assertEquals("the process of the session before is not watched", emptyList<Int>(), afterTheFirst)
        assertEquals(listOf(2), died)
    }

    /** The lifecycle over these sessions: the app's death alone, told by its token, has all released. */
    @Test
    fun theDeathOfTheAppThatAcceptedReleasesEverythingOnceTheGraceIsOver() {
        val token = FakeAppToken()
        val host = Host(token)
        val driver = LifecycleDriver(HelperLifecycle(LAUNCH, GRACE_MS, CHECK_MS), Handler(Looper.getMainLooper()), host)
        host.sessions = HelperSessions(driver::postAppDied)
        driver.post(Event.Start)
        advance(0)

        token.end()
        advance(GRACE_MS - 1)
        val withinTheGrace = host.released
        advance(1)

        assertEquals("within the grace", 0, withinTheGrace)
        assertEquals("once it is over", 1, host.released)
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    /** A helper whose handoff is accepted with [token], by an app that does not come back. */
    private class Host(
        private val token: FakeAppToken,
    ) : LifecycleDriver.Host {
        lateinit var sessions: HelperSessions
        var released = 0

        override fun deliver(nonce: String): Outcome = sessions.begin(Reply.Accepted(NEXT, token))

        override fun appRunning(): Boolean = false

        override fun appGenuine(): Boolean = true

        override fun beginShutdown() = Unit

        override fun releaseAll() {
            released++
        }

        override fun exit(
            code: Int,
            why: String,
        ) = Unit
    }

    private companion object {
        val LAUNCH = "a".repeat(64)
        val NEXT = "b".repeat(64)
        val LAST = "c".repeat(64)
        const val GRACE_MS = 10_000L
        const val CHECK_MS = 30_000L
    }
}
