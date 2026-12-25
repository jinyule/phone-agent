package dev.phoneagent.privileged.helper

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

/** Whose death the helper is told, and that the app's token stays held for as long as it is watched. */
@RunWith(RobolectricTestRunner::class)
class AppDeathWatchTest {
    /** The app process' token: [end] is its death. */
    private class Token(
        private val dead: Boolean = false,
    ) : Binder() {
        val links = mutableListOf<IBinder.DeathRecipient>()

        override fun linkToDeath(
            recipient: IBinder.DeathRecipient,
            flags: Int,
        ) {
            if (dead) throw DeadObjectException()
            links += recipient
        }

        override fun unlinkToDeath(
            recipient: IBinder.DeathRecipient,
            flags: Int,
        ): Boolean = links.remove(recipient)

        fun end() = links.toList().forEach { it.binderDied() }
    }

    private val died = mutableListOf<Int>()
    private val watch = AppDeathWatch { died += it }

    /** Garbage is collected, seen by an object nothing holds; fails when none was within [GC_LIMIT_S]. */
    @Suppress("ExplicitGarbageCollectionCall") // What a collection keeps is what the test is about.
    private fun collectGarbage() {
        val unheld = WeakReference(Any())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(GC_LIMIT_S)
        while (unheld.get() != null && System.nanoTime() < end) {
            System.gc()
            Thread.sleep(GC_PAUSE_MS)
        }
        assertEquals("nothing was collected", null, unheld.get())
    }

    /** In a function of its own: no local of the test holds the token. */
    private fun watched(session: Int): WeakReference<Token> {
        val token = Token()
        watch.watch(session, token)
        return WeakReference(token)
    }

    @Test
    fun theWatchedTokenIsHeldWhenGarbageIsCollected() {
        val token = watched(1)
        repeat(GC_ROUNDS) { collectGarbage() }
        assertNotNull("nothing holds the app's token: its death would not be told", token.get())
        token.get()?.end()
        assertEquals(listOf(1), died)
    }

    @Test
    fun theNextHandoffsTokenReplacesTheOneBefore() {
        val first = Token()
        val second = Token()
        watch.watch(1, first)
        watch.watch(2, second)
        first.end()
        assertEquals("the death of a process no longer served was told", emptyList<Int>(), died)
        assertTrue("the first token is still linked", first.links.isEmpty())
        second.end()
        assertEquals(listOf(2), died)
    }

    /** The app process that is still there takes the helper back: the same token, a new session. */
    @Test
    fun theSameTokenWatchedAgainTellsItsDeathOnceAsTheNewSession() {
        val token = Token()
        watch.watch(1, token)
        watch.watch(2, token)
        token.end()
        assertEquals(listOf(2), died)
    }

    @Test
    fun aProcessThatEndedDuringTheHandoffIsToldAtOnceAndTheNextIsWatched() {
        watch.watch(1, Token(dead = true))
        assertEquals(listOf(1), died)
        val next = Token()
        watch.watch(2, next)
        next.end()
        assertEquals(listOf(1, 2), died)
    }

    private companion object {
        const val GC_LIMIT_S = 10L
        const val GC_PAUSE_MS = 10L
        const val GC_ROUNDS = 3
    }
}
