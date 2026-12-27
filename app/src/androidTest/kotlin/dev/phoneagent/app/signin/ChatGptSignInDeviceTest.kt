package dev.phoneagent.app.signin

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.R
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.appServices
import dev.phoneagent.app.model.chatgpt.KeptSignIn
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.ui.settings.SettingsTags
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Signing in to ChatGPT with the phone's own browser, Keystore and pages, against servers on this
 * phone ([LocalIssuer], [PlanModelServer]); nothing reaches OpenAI. It taps through the app as the
 * user would: signing in, choosing, testing and saving a model, a task with it, signing out, the
 * task then refused, and deleting; also refusing, not allowing the plan, and a task while signing in.
 *
 * It replaces the app's model settings, lets the app post notifications and deletes the ChatGPT
 * sign-ins it made: use a test device. Before it runs:
 * - the screen is on and unlocked, and the default browser is past its welcome pages;
 * - the phone setup is done, as one of the tests runs a task;
 * - the app has no ChatGPT sign-in, or every test fails and the sign-ins stay as they are;
 * - no other test runs in the same process: one that used the app's model services before leaves
 *   them reaching OpenAI, and every test here then fails before it does anything. So always give
 *   the class, as below, and never run it with the whole suite.
 * ```
 * adb -s <device> shell am instrument -w -e class dev.phoneagent.app.signin.ChatGptSignInDeviceTest \
 *     dev.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class ChatGptSignInDeviceTest {
    private val main: ActivityScenario<MainActivity> = ActivityScenario.launch(MainActivity::class.java)

    @Before
    fun openTheModels() {
        issuer.consent = LocalIssuer.Consent.APPROVE
        issuer.scopes = ChatGptEndpoints.SCOPES
        tap(R.string.nav_models)
        find(R.string.plan_sign_in)
    }

    @After
    fun deleteTheSignIns() {
        main.close()
        runBlocking { own.deleteOwn() }
    }

    private fun text(
        @StringRes id: Int,
        vararg arguments: Any,
    ) = app.getString(id, *arguments)

    private fun tap(
        @StringRes id: Int,
    ) = screen.tap(text(id))

    private fun find(
        @StringRes id: Int,
    ) = screen.find(text(id))

    /** Taps [button], which opens the browser, and comes back once the sign-in kept is [access]. */
    private fun signIn(
        @StringRes button: Int = R.string.plan_sign_in,
        access: PlanAccess = PlanAccess.READY,
    ) {
        tap(button)
        screen.awaitBrowser()
        screen.await("a sign-in that is $access", ShownScreen.BROWSER_MS) {
            kept().any { it.access == access }.takeIf { it }
        }
        screen.backToApp()
    }

    private fun send(command: String) {
        tap(R.string.nav_chat)
        screen.type(command)
        tap(R.string.chat_send)
    }

    @Test
    fun fromSigningInToATaskToDeleting() {
        val earlier = models.tokens.size
        signIn()
        val token = issuer.issued.last().access
        find(R.string.plan_end_signed_in)
        tap(R.string.plan_choose_model)
        screen.tap(PlanModelServer.MODEL)
        // The form for an API key, further down, has a button that says the same.
        screen.tapTagged(SettingsTags.PLAN_TEST_AND_SAVE)
        find(R.string.plan_saved)
        find(R.string.plan_in_use)

        send("Say hello")
        screen.find(PlanModelServer.REPLY)
        assertEquals("every request carries the sign-in's token", setOf(token), models.tokens.drop(earlier).toSet())

        tap(R.string.nav_models)
        tap(R.string.plan_sign_out)
        find(R.string.plan_signed_out)
        find(R.string.plan_access_sign_in_needed)
        val before = models.tokens.size
        send("Say hello again")
        find(R.string.task_problem_sign_in_needed)
        // The message is given back, just after why it was not sent is said.
        screen.awaitTyped("Say hello again")
        assertEquals("nothing is sent once signed out", before, models.tokens.size)

        tap(R.string.nav_models)
        tap(R.string.plan_delete)
        find(R.string.plan_delete_title)
        // The dialog is a window of its own: the only "Delete" in it is the one that confirms.
        tap(R.string.plan_delete)
        find(R.string.plan_deleted)
        assertEquals(emptyList<KeptSignIn>(), kept())
    }

    @Test
    fun refusingInTheBrowserKeepsNothing() {
        issuer.consent = LocalIssuer.Consent.DENY
        val earlier = issuer.requests.size
        tap(R.string.plan_sign_in)
        screen.awaitBrowser()
        screen.await("the browser at the sign-in page", ShownScreen.BROWSER_MS) {
            issuer.requests
                .drop(earlier)
                .any { it.startsWith(LocalIssuer.SIGN_IN_PAGE) }
                .takeIf { it }
        }
        // The browser then takes the refusal to the app; back before that, and it would never get there.
        find(R.string.sign_in_page_message)
        screen.backToApp()
        find(R.string.plan_end_denied)
        assertEquals(emptyList<KeptSignIn>(), kept())
    }

    @Test
    fun withoutThePlanTheSignInIsKeptAndSaysWhatToDo() {
        issuer.scopes = ChatGptEndpoints.SCOPES.removeSuffix(" " + ChatGptEndpoints.PLAN_SCOPE)
        signIn(access = PlanAccess.PLAN_OFF)
        find(R.string.plan_access_off)
        issuer.scopes = ChatGptEndpoints.SCOPES
        signIn(R.string.plan_allow)
        find(R.string.plan_choose_model)
        assertEquals(listOf(PlanAccess.READY), kept().map { it.access })
    }

    @Test
    fun whileSigningInNoTaskStartsAndGoingToAnotherPageEndsIt() {
        issuer.consent = LocalIssuer.Consent.WAIT
        tap(R.string.plan_sign_in)
        screen.awaitBrowser()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertEquals("a sign-in holds the phone", null, Tasks.of(app).holdForSignIn())
        }
        screen.backToApp()
        find(R.string.plan_signing_in)
        tap(R.string.nav_chat)
        assertEquals("the chat is up", "", screen.typed())
        tap(R.string.nav_models)
        // Enabled again once the attempt is over.
        find(R.string.plan_sign_in)
        screen.gone(text(R.string.plan_signing_in))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val free = Tasks.of(app).holdForSignIn()
            assertNotNull("the phone is given back", free)
            free?.close()
        }
        assertTrue(kept().isEmpty())
    }

    private companion object {
        lateinit var issuer: LocalIssuer
        lateinit var models: PlanModelServer
        lateinit var own: OwnSignIns
        val screen by lazy { ShownScreen(InstrumentationRegistry.getInstrumentation()) }
        val app: Context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

        /** The sign-ins on this phone. */
        fun kept(): List<KeptSignIn> = runBlocking { own.kept() }

        /**
         * Has the app sign in and ask models on this phone, or fails, and with it the class, before
         * anything of the app was opened: when the app's own services, which reach OpenAI, were
         * given out in this process already ([ModelServices.install]), or the user is signed in.
         */
        @JvmStatic
        @BeforeClass
        fun serveOnThisPhone() {
            issuer = LocalIssuer()
            models = PlanModelServer()
            val services = appServices(app, issuer.builder, models.checks, models::adapters)
            ModelServices.install(app, services)
            own = OwnSignIns(services)
            runBlocking { own.requireNone() }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                screen.grant(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        @JvmStatic
        @AfterClass
        fun stop() {
            models.close()
            issuer.close()
        }
    }
}
