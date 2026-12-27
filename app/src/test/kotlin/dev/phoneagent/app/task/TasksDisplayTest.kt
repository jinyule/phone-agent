package dev.phoneagent.app.task

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.Executors

/**
 * Where the tasks of the app's own controller ([Tasks.of]) run, over the app's own displays
 * ([AppSurfaces]) and the user's saved choice ([TaskPrefs]); the helper behind the displays is
 * fake, and nothing listens where the model is.
 */
@RunWith(AndroidJUnit4::class)
class TasksDisplayTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val io = Executors.newFixedThreadPool(IO_THREADS).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val source = FakeSource()
    private lateinit var surfaces: HelperSurfaces
    private val tasks by lazy { Tasks.of(context) }

    @Before
    fun aMainModelWithoutAKey() {
        val profile =
            ProviderProfile(
                id = ProviderId("custom"),
                displayName = "127.0.0.1",
                protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "http://127.0.0.1:9/v1",
                credential = Credential.None,
            )
        val settings =
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile = profile)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, SettingsFixtures.MAIN)),
            )
        File(context.filesDir, ModelSettingsFile.NAME)
            .writeText(Json.encodeToString(serializer<ModelSettings>(), settings))
    }

    @After
    fun end() {
        tasks.stop()
        until("the task ends") { !tasks.view.value.stoppable }
        scope.cancel()
        io.close()
    }

    /** The app's displays, with a helper only when [connected]. */
    private fun displays(connected: Boolean) {
        // Connected before the displays look: they are never without a helper.
        if (connected) source.helper = FakeHelperCore()
        surfaces = HelperSurfaces(source, FakeDevice(), scope, io = io)
        AppSurfaces.install(context, surfaces)
    }

    @Test(timeout = TEST_MS)
    fun aTaskFromTheChatRunsOnAnAgentDisplay() {
        displays(connected = true)

        tasks.send("open the settings")
        until("the task starts") { tasks.view.value.task != null }

        assertEquals(setOf(tasks.view.value.task), surfaces.holders)
        assertNull("not said to run on the main display", tasks.view.value.mainDisplay)
        assertNull(tasks.view.value.question)
    }

    @Test(timeout = TEST_MS)
    fun aTaskTheUserWantsInFrontRunsOnTheMainDisplayAndAsksNothing() {
        displays(connected = true)
        TaskPrefs(context).onMain = true

        tasks.send("open the settings")
        until("the task starts") { tasks.view.value.task != null }

        assertEquals(SurfacePlan.Main(reason = null), tasks.view.value.mainDisplay)
        assertNull(tasks.view.value.question)
        assertEquals(emptySet<TaskId>(), surfaces.holders)
    }

    @Test(timeout = TEST_MS)
    fun theUsersChoiceIsReadForEachTask() {
        displays(connected = true)
        TaskPrefs(context).onMain = true
        tasks.send("open the settings")
        until("the first task starts") { tasks.view.value.task != null }
        val first = tasks.view.value.task
        tasks.stop()
        until("the first task ends") { !tasks.view.value.stoppable }
        TaskPrefs(context).onMain = false

        tasks.newTask()
        tasks.send("open the settings again")
        until("the second task starts") {
            tasks.view.value.task
                .let { it != null && it != first }
        }

        assertNull(tasks.view.value.mainDisplay)
        assertEquals(setOf(tasks.view.value.task), surfaces.holders)
    }

    @Test(timeout = TEST_MS)
    fun withoutAHelperATaskAsksBeforeItRunsOnTheMainDisplay() {
        displays(connected = false)

        tasks.send("open the settings")
        reached { tasks.view.value.question != null || tasks.view.value.task != null }

        val question = tasks.view.value.question
        val reason = SurfaceUnavailableReason.PRIVILEGE_NOT_READY
        assertEquals(
            "the question the user sees",
            StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL), reason),
            question?.ask,
        )
        assertNull("no task before the answer", tasks.view.value.task)

        tasks.answerStart(checkNotNull(question).id, StartOption.CONTINUE)
        until("the task starts") { tasks.view.value.task != null }
        assertEquals(SurfacePlan.Main(reason), tasks.view.value.mainDisplay)
    }

    /** Runs the main thread's work until [met]; throws when [what] does not come within [WAIT_MS]. */
    private fun until(
        what: String,
        met: () -> Boolean,
    ) = check(reached(met)) { "waited $WAIT_MS ms until $what: ${tasks.view.value}" }

    /** Runs the main thread's work until [met], for at most [WAIT_MS]; whether it came to that. */
    private fun reached(met: () -> Boolean): Boolean {
        val end = System.nanoTime() + WAIT_MS * NANOS_PER_MS
        while (!met()) {
            if (System.nanoTime() >= end) return false
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MS)
        }
        return true
    }

    private companion object {
        const val IO_THREADS = 4
        const val POLL_MS = 5L
        const val WAIT_MS = 20_000L
        const val TEST_MS = 60_000L
        const val NANOS_PER_MS = 1_000_000L
    }
}
