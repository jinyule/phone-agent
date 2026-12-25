package dev.phoneagent.app.task

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.util.Size
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors

/**
 * An app an action opened on the user's display is moved back to the agent display, where the
 * model is to read on: of an app the policy keeps from the model, nothing on its screen reaches it.
 * The task runs as the product assembles it, over a fake helper and accessibility service.
 */
@RunWith(AndroidJUnit4::class)
class SpilledListedAppTest {
    @Test(timeout = TEST_MS)
    fun aBankAppMovedBackShowsTheModelNothingOfItsScreen() {
        val seen = seenAfterTheSpillOf("com.icbc")

        assertEquals("moved back, muted, its text withheld", Seen(movedBack = true, muted = true, text = false), seen)
    }

    /** The control: the same page of an app that is on no list is shown. */
    @Test(timeout = TEST_MS)
    fun anotherAppMovedBackIsShownToTheModel() {
        val seen = seenAfterTheSpillOf("com.example.notes")

        assertEquals(Seen(movedBack = true, muted = true, text = true), seen)
    }

    /** What became of the app that spilled, and whether the model was sent [MARK], the text on its page. */
    private data class Seen(
        val movedBack: Boolean,
        val muted: Boolean,
        val text: Boolean,
    )

    /** A run whose "back" on the agent display opens [packageName] on the main one. */
    private fun seenAfterTheSpillOf(packageName: String): Seen =
        runBlocking {
            val io = Executors.newFixedThreadPool(IO_THREADS).asCoroutineDispatcher()
            val scope = CoroutineScope(SupervisorJob() + io)
            val host = FakeHost()
            try {
                val helper = FakeHelperCore()
                // Connected before the displays look: they are never without a helper.
                val source = FakeSource().also { it.helper = helper }
                val surfaces = HelperSurfaces(source, FakeDevice().also { it.host = host }, scope, io = io)
                val plan = withTimeout(WAIT_MS) { DisplayPlanner(surfaces, io).plan(TASK) } as SurfacePlan.Agent
                val display = plan.held.displayId
                host.sizes += display to Size(1000, 2000)
                host.windows = mapOf(display to listOf(page("com.example.chat", "Chats", display)))
                AgentAccessibility.attach(host)
                helper.onCall = { call ->
                    if (call.startsWith("injectKey ") ||
                        call.startsWith("moveTask ")
                    ) {
                        host.flow.tryEmit(changed(display))
                    }
                    if (call.startsWith("injectKey $display ")) {
                        helper.top[0] = SPILLED
                        helper.arrivals += arrival(packageName)
                    }
                    if (call == "moveTask $SPILLED $display") {
                        host.windows = mapOf(display to listOf(page(packageName, MARK, display)))
                    }
                }
                val model =
                    FakeChatModel()
                        .calls(call("c1", "phone_observe", """{"image":false,"reason":"look"}"""))
                        .calls(call("c2", "phone_key", """{"key":"back","reason":"go back"}"""))
                        .answers("done")

                val run =
                    session(
                        model,
                        plan,
                        io,
                    ).start(SessionId("s"), TaskStarted(SecurityLevel.STANDARD, false), scope)
                run.followup(UserInput(listOf(Part.Text("go on"))))
                withTimeout(WAIT_MS) { run.phase.first { it == Phase.Done } }

                val sent = model.requests.last().toString()
                check("Chats" in sent) { "the screen before was not shown: $sent" }
                Seen(helper.on[SPILLED] == display, helper.muted[packageName] == true, MARK in sent)
            } finally {
                AgentAccessibility.detach(host)
                scope.coroutineContext.job.cancelAndJoin()
                io.close()
            }
        }

    /** A page of [packageName] on [display] with [text] on it. */
    private fun page(
        packageName: String,
        text: String,
        display: Int,
    ) = window(
        node("android.widget.TextView", Rect(0, 0, 900, 200), packageName) { this.text = text },
        displayId = display,
    )

    /** The display changed: what the screen port waits for after an action and a move. */
    private fun changed(display: Int) =
        A11yEvent(display, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "com.example.chat", null)

    private fun arrival(packageName: String) =
        MainArrival(
            SPILLED,
            packageName,
            userId = 0,
            at = SystemClock.uptimeMillis(),
            from = SpillJudge.NEW,
            sameTask = false,
            standard = true,
            now = 0,
            seq = 0,
        )

    /** The task on [plan] as the app's launcher puts it together. */
    private fun session(
        model: FakeChatModel,
        plan: SurfacePlan.Agent,
        work: CoroutineDispatcher,
    ): AppTaskSession {
        val config = ProductConfig(setOf("dev.phoneagent"), setOf("PhoneAgent"))
        val assembly = assemble(model, config)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val device = TaskDevice.of(context, plan, plan.task, assembly.analyzer, config.tuning)
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("spill"))
        val setup = assembly.setup(plan.task, files, device.screen, device.surfaces, device.apps)
        return AppTaskSession(setup, work, plan)
    }

    private companion object {
        /** The Android task that spills. */
        const val SPILLED = 7
        const val MARK = "MARK_BALANCE"
        const val IO_THREADS = 4
        const val WAIT_MS = 20_000L
        const val TEST_MS = 60_000L
    }
}
