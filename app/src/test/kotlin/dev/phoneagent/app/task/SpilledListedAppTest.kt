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
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
                val model = FakeChatModel()
                val launched = withTimeout(WAIT_MS) { launcher(model, surfaces, io).start(scope, TaskOptions()) }
                val display = (launched.session.plan as SurfacePlan.Agent).held.displayId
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
                model
                    .calls(call("c1", "phone_observe", """{"image":false,"reason":"look"}"""))
                    .calls(call("c2", "phone_key", """{"key":"back","reason":"go back"}"""))
                    .answers("done")

                val run = launched.runtime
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

    /** The app's launcher, its tasks on a display of [surfaces] and talking to [model]. */
    private fun launcher(
        model: FakeChatModel,
        surfaces: HelperSurfaces,
        io: CoroutineDispatcher,
    ): AppTaskLauncher {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val local = SettingsFixtures.local
        val settings =
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile = local)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(local.id, SettingsFixtures.MAIN)),
            )
        File(context.filesDir, ModelSettingsFile.NAME)
            .writeText(Json.encodeToString(serializer<ModelSettings>(), settings))
        val services = ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher())
        val steps = StartSteps(planner = DisplayPlanner(surfaces, io))
        return AppTaskLauncher(context, services, work = io, steps = steps, io = io) { _, config ->
            assemble(model, config)
        }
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
