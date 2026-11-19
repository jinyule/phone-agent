package dev.phoneagent.app.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.UnrecoverableKeyException

/** What the log may hold of a failure whose messages it may not: the classes along its causes. */
class CauseClassesTest {
    @Test
    fun `the classes along the causes, outermost first, each once, and no message`() {
        val failure =
            IOException(
                "outer $TEXT",
                IOException("again $TEXT", UnrecoverableKeyException(TEXT).initCause(GeneralSecurityException(TEXT))),
            )
        assertEquals(
            "java.io.IOException < java.security.UnrecoverableKeyException < java.security.GeneralSecurityException",
            failure.causeClasses(),
        )
    }

    @Test
    fun `a failure without a cause is its own class`() {
        assertEquals("java.lang.IllegalStateException", IllegalStateException(TEXT).causeClasses())
    }

    @Test(timeout = TIMEOUT_MS)
    fun `causes that form a loop end the walk at the failure met again`() {
        // Throwable.initCause refuses only a failure as its own cause: two may name each other.
        val first = IllegalStateException(TEXT)
        val second = IOException(TEXT, first)
        first.initCause(second)
        assertTrue(first.cause === second && second.cause === first)
        // The same loop, of failures whose cause stops a walk that goes on instead of hanging the test.
        val outer = LoopedState()
        val inner = LoopedIo()
        outer.other = inner
        inner.other = outer
        val walked = runCatching { outer.causeClasses() }
        assertEquals(Result.success("${LoopedState::class.java.name} < ${LoopedIo::class.java.name}"), walked)
    }

    /** A failure whose cause is [other], read at most [MAX_READS] times. */
    private class LoopedState : IllegalStateException(TEXT) {
        var other: Throwable? = null
        private var reads = 0

        override val cause: Throwable?
            get() = other.also { check(++reads <= MAX_READS) { "the cause was read $reads times: the walk loops" } }
    }

    /** As [LoopedState], of another class. */
    private class LoopedIo : IOException(TEXT) {
        var other: Throwable? = null
        private var reads = 0

        override val cause: Throwable?
            get() = other.also { check(++reads <= MAX_READS) { "the cause was read $reads times: the walk loops" } }
    }
}

/** Stands for what the Keystore may put in a failure's message. */
private const val TEXT = "user_0_keystore_alias_marker"

private const val TIMEOUT_MS = 30_000L

/** Far more reads of a cause than a walk over two failures needs. */
private const val MAX_READS = 100
