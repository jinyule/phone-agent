package dev.phoneagent.app.adb

import org.junit.Assert.assertEquals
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
}

/** Stands for what the Keystore may put in a failure's message. */
private const val TEXT = "user_0_keystore_alias_marker"
