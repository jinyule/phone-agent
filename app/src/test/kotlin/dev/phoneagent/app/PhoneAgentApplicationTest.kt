package dev.phoneagent.app

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val WAIT_S = 5L

@RunWith(AndroidJUnit4::class)
class PhoneAgentApplicationTest {
    @Test
    fun `process start hands the helper launches to the background and returns before they start`() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val held = mutableListOf<Runnable>()
        var started = 0
        app.startUp(held::add) { started++ }
        assertEquals(0, started)
        held.single().run()
        assertEquals(1, started)
    }

    @Test
    fun `by default the helper launches start on another thread than the caller's`() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val ran = CompletableFuture<Thread>()
        app.startUp { ran.complete(Thread.currentThread()) }
        assertNotSame(Thread.currentThread(), ran.get(WAIT_S, TimeUnit.SECONDS))
    }
}
