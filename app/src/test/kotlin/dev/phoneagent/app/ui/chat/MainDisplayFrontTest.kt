package dev.phoneagent.app.ui.chat

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.service.AgentAccessibility
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [MainDisplayReturn] reads the main display from the accessibility service: its top-most
 * application window, which counts only when its package can be read, not a window under it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy
@RunWith(AndroidJUnit4::class)
class MainDisplayFrontTest {
    private val under = node("android.widget.FrameLayout", Rect(0, 0, 1000, 2000), pkg = "com.example.notes")

    /** Leaves with [host] attached and the default timings: whether it was done within 1 s, and what it returned. */
    private fun TestScope.leaveOn(host: FakeHost): Pair<Boolean, Boolean> {
        AgentAccessibility.attach(host)
        try {
            val returns = MainDisplayReturn("dev.phoneagent", io = StandardTestDispatcher(testScheduler))
            val settled = async { returns.leave { true } }
            advanceTimeBy(1_000)
            val early = settled.isCompleted
            advanceTimeBy(1_001)
            check(settled.isCompleted) { "the wait outlived its limit" }
            return early to settled.getCompleted()
        } finally {
            AgentAccessibility.detach(host)
        }
    }

    @Test
    fun anUnreadableTopWindowIsNotTakenForTheAppUnderIt() =
        runTest {
            val host =
                FakeHost(
                    windows =
                        mapOf(0 to listOf(window(under, id = 1, layer = 1), window(null, id = 2, layer = 2))),
                )

            val (early, settled) = leaveOn(host)
            assertFalse("not settled on the window under an unreadable one", early)
            assertFalse(settled)
        }

    @Test
    fun anotherAppsReadableTopWindowSettles() =
        runTest {
            val host = FakeHost(windows = mapOf(0 to listOf(window(under, id = 1, layer = 1))))

            val (early, settled) = leaveOn(host)
            assertTrue("settled well before the limit", early)
            assertTrue(settled)
        }
}
