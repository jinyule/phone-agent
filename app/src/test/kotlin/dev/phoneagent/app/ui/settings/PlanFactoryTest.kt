package dev.phoneagent.app.ui.settings

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.PhoneAgentApplication
import dev.phoneagent.app.model.ModelAdapters
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.planSettings
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.task.AppTaskLauncher
import dev.phoneagent.app.task.StartedTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.testing.openAiAdaptersTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The ChatGPT part of the settings as the app makes it: on the process's services, tasks and browser. */
@RunWith(AndroidJUnit4::class)
class PlanFactoryTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val issuer = LocalIssuer()
    private val openAi = FakeProvider().apply { trialBody = REPLY }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val services =
        ModelServices(
            lazy { app.filesDir },
            lazy { app.noBackupFilesDir },
            SoftwareCipher(),
            chatGpt = issuer.builder,
            adaptersOn = {
                ModelAdapters(openAiAdaptersTo(openAi.baseUrl.removeSuffix("/v1"), it), AnthropicAdapters(it))
            },
        )
    private val store = ViewModelStore()
    private val model by lazy {
        val extras =
            MutableCreationExtras().apply { set(ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY, app) }
        ViewModelProvider.create(store, PlanViewModel.Factory, extras)[PlanViewModel::class]
    }

    @After
    fun stop() {
        store.clear()
        scope.cancel()
        ShadowLooper.idleMainLooper()
        openAi.close()
        issuer.close()
    }

    /** Runs the main thread's work until [done], for a bounded time; whether it came to that. */
    private fun came(done: () -> Boolean): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        while (!done() && System.nanoTime() < end) {
            ShadowLooper.idleMainLooper(POLL_MS, TimeUnit.MILLISECONDS)
            Thread.sleep(POLL_MS)
        }
        return done()
    }

    private fun signedIn() =
        runBlocking {
            ModelSettingsFile(File(app.filesDir, ModelSettingsFile.NAME)).save(planSettings())
            services.reload()
            val page = services.chatGptSignIns.chatGpt().newRegistration(PLAN_REF)
            check(page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent")).result.signedIn)
        }

    @Test
    fun signingOutStopsTheTaskBeforeItsTokenIsRevoked() {
        ModelServices.install(app, services)
        signedIn()
        var started: StartedTask? = null
        val launcher = AppTaskLauncher(app, services)
        val tasks =
            TaskController(scope) { tasksScope, _ ->
                launcher.start(tasksScope, TaskOptions(planned = false)).also { started = it }
            }
        Tasks.install(app, tasks)
        val answers = openAi.holdTrials()
        tasks.send("open mail")
        assertTrue("the task waits for the model", came { answers.arrival.isCompleted })
        assertTrue(
            "the page has the sign-in",
            came {
                model.page.value.signIns
                    ?.size == 1
            },
        )

        val revoking = CountDownLatch(1)
        issuer.revoking = revoking
        val kept = checkNotNull(model.page.value.signIns).single()
        model.end(kept, delete = false)
        assertTrue("ChatGPT is told", came { issuer.requests.any { it.startsWith("/oauth/revoke") } })
        val phase = started?.runtime?.phase?.value
        assertTrue("the task's run as its token goes: $phase", phase is Phase.Stopped)

        val sent = openAi.requests.size
        revoking.countDown()
        answers.release()
        assertTrue("signed out", came { model.page.value.work is PlanWork.Ended })
        tasks.send("go on")
        assertTrue("the task asks for a sign-in", came { tasks.view.value.problem == TaskProblem.SIGN_IN_NEEDED })
        assertEquals("nothing more is sent with the old token", sent, openAi.requests.size)
    }

    @Test
    fun theUsagePageOpensInTheBrowser() {
        ModelServices.install(app, services)
        val packages = shadowOf(app.packageManager)
        val component = ComponentName(BROWSER, "$BROWSER.Browser")
        packages.addActivityIfNotPresent(component).exported = true
        val links =
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("http")
                addDataScheme("https")
            }
        packages.addIntentFilterForActivity(component, links)
        val activity = shadowOf(buildActivity(Activity::class.java).setup().get())

        model.openUsage()
        came { activity.peekNextStartedActivity() != null }
        val page = activity.nextStartedActivity
        assertEquals(listOf(BROWSER, "https://chatgpt.com/settings/usage"), listOf(page?.`package`, page?.dataString))
    }

    private companion object {
        const val BROWSER = "com.example.browser"
        const val WAIT_S = 20L
        const val POLL_MS = 10L
        const val REPLY =
            """data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant",""" +
                """"content":[{"type":"output_text","text":"hello"}]}}""" + "\n\n" +
                """data: {"type":"response.completed","response":{"status":"completed"}}""" + "\n\n"
    }
}
