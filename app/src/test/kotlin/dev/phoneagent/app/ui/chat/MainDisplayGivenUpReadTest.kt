package dev.phoneagent.app.ui.chat

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.service.AgentAccessibility
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** How long the test waits for its reader thread at most, in seconds. */
private const val THREAD_BOUND_S = 5L

/** The queries of a window's root made in the process. */
private val rootQueries = AtomicInteger()

/** A window that counts the queries of its root ([rootQueries]). */
@Implements(AccessibilityWindowInfo::class)
class RootCountingWindow : ShadowAccessibilityWindowInfo() {
    @Implementation
    override fun getRoot(): AccessibilityNodeInfo? {
        rootQueries.incrementAndGet()
        return super.getRoot()
    }
}

/**
 * A read of the main display given up (its wait reached the limit) while its query of the windows
 * blocked makes no query of a window's root once that query returns: it ends there.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy
@Config(shadows = [RootCountingWindow::class])
@RunWith(AndroidJUnit4::class)
class MainDisplayGivenUpReadTest {
    @Test
    fun aReadGivenUpInItsWindowQueryQueriesNoRootAfterIt() =
        runTest {
            rootQueries.set(0)
            val bounds = Rect(0, 0, 100, 100)
            val other = window(node("android.widget.FrameLayout", bounds, pkg = "com.example.notes"))
            val began = CountDownLatch(1)
            val release = CountDownLatch(1)
            val queries = AtomicInteger()
            val host =
                object : ScreenHost by FakeHost() {
                    override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
                        queries.incrementAndGet()
                        began.countDown()
                        return if (release.await(THREAD_BOUND_S, TimeUnit.SECONDS)) listOf(other) else emptyList()
                    }
                }
            val reader = Executors.newSingleThreadExecutor()
            val returns =
                MainDisplayReturn(
                    "dev.phoneagent",
                    ReturnTimings(limitMs = 100, quietMs = 0),
                    reader.asCoroutineDispatcher(),
                )
            AgentAccessibility.attach(host)
            try {
                val settled = async { returns.leave { true } }
                runCurrent()
                assertTrue("the query of the windows began", began.await(THREAD_BOUND_S, TimeUnit.SECONDS))
                advanceTimeBy(101)
                assertFalse("given up at the limit", settled.await())

                release.countDown()
                reader.submit {}.get(THREAD_BOUND_S, TimeUnit.SECONDS)
                assertEquals(1, queries.get())
                assertEquals("no root queried once the read was given up", 0, rootQueries.get())
            } finally {
                release.countDown()
                AgentAccessibility.detach(host)
                returns.close()
                reader.shutdown()
                assertTrue("the reader ended", reader.awaitTermination(THREAD_BOUND_S, TimeUnit.SECONDS))
            }
        }
}
