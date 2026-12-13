package dev.phoneagent.app.ui.chat

import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.ApprovalAsked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** How far the clock moves at a time, each read of the display (on a real thread) let back first. */
private const val STEP_MS = 10L

/** How long a read of the display is waited for at most, in nanoseconds. */
private const val READ_WAIT_NS = 1_000_000_000L

/**
 * The chat the app builds ([ChatViewModel.Factory]) reads the main display from the accessibility
 * service, and takes this app's own package for this app: an approval waits while this app's
 * window is on top of the main display, and goes once another app's window settled there.
 */
@OptIn(ExperimentalCoroutinesApi::class) // setMain, resetMain
@RunWith(AndroidJUnit4::class)
class ChatFactoryReturnTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
    private val task = FakeTask()
    private val prompt = PromptId("prompt-1")
    private val windows = FakeHost()
    private val host = CountingHost(windows)

    /** A host whose reads of the windows are counted, begun and ended. */
    private class CountingHost(
        private val inner: FakeHost,
    ) : ScreenHost by inner {
        val begun = AtomicInteger()
        val ended = AtomicInteger()

        override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
            begun.incrementAndGet()
            return inner.windowsOn(displayId).also { ended.incrementAndGet() }
        }
    }

    @Before
    fun attach() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        AgentAccessibility.attach(host)
    }

    @After
    fun detach() {
        AgentAccessibility.detach(host)
        scope.cancel()
        Dispatchers.resetMain()
    }

    /** [pkg]'s window alone on top of the main display. */
    private fun onTop(pkg: String) {
        val root = node("android.widget.FrameLayout", Rect(0, 0, 1000, 2000), pkg = pkg)
        windows.windows = mapOf(0 to listOf(window(root, id = pkg.length, layer = 1)))
    }

    /** Moves the clock on by [ms], [STEP_MS] at a time, each read begun let end first. */
    private fun advance(ms: Long) {
        repeat((ms / STEP_MS).toInt()) {
            scheduler.advanceTimeBy(STEP_MS)
            scheduler.runCurrent()
            val until = System.nanoTime() + READ_WAIT_NS
            while (host.begun.get() != host.ended.get() && System.nanoTime() < until) Thread.onSpinWait()
            // What a read found comes back through the main dispatcher once the read ended.
            Thread.sleep(1)
            scheduler.runCurrent()
        }
    }

    @Test
    fun theAppsChatWaitsWhileThisAppIsOnTopAndAnswersOnceAnotherAppSettledThere() {
        val tasks = TaskController(scope) { _, _ -> task.started }
        Tasks.install(app, tasks)
        val chat =
            ViewModelProvider.create(
                ViewModelStore(),
                ChatViewModel.Factory,
                MutableCreationExtras().apply { set(ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY, app) },
            )[ChatViewModel::class]
        tasks.send("delete the note")
        scheduler.runCurrent()
        task.append(
            ApprovalAsked(prompt, ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note"), 1000),
        )
        task.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
        scheduler.runCurrent()
        onTop(app.packageName)

        chat.answer(chat.view.value.task, prompt, UserReply.Approve) { true }
        advance(1_000)
        assertEquals("no answer while this app is on top", emptyList<Any>(), task.run.answers)
        onTop("com.example.notes")
        advance(600)
        assertEquals("answered before the limit", listOf(prompt to UserReply.Approve), task.run.answers)
    }
}
