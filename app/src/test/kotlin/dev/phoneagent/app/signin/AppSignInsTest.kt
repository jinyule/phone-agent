package dev.phoneagent.app.signin

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.PhoneAgentApplication
import dev.phoneagent.app.browser.BrowserPages
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.task.Tasks
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

@RunWith(AndroidJUnit4::class)
class AppSignInsTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val opener = openerOn()

    private fun openerOn(here: CoroutineDispatcher = Dispatchers.Unconfined) =
        frontOpener(app.front, BrowserPages(app), here, here)

    private fun browser() {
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
    }

    @Test
    fun thePageOpensFromTheActivityInFront() =
        runBlocking {
            browser()
            val activity = buildActivity(Activity::class.java).setup().get()
            var opened = 0
            assertEquals(OpenResult.OPENED, opener.open(PAGE) { opened++ })
            assertEquals(1, opened)
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(listOf(BROWSER, PAGE), listOf(started.`package`, started.dataString))
        }

    @Test
    fun onceTheUserLeftTheAppNoBrowserComesUp() =
        runBlocking {
            browser()
            val activity = buildActivity(Activity::class.java).setup().pause().get()
            var opened = 0
            assertEquals(OpenResult.LAUNCH_FAILED, opener.open(PAGE) { opened++ })
            assertEquals(0, opened)
            assertNull(shadowOf(activity).nextStartedActivity)
        }

    @Test
    fun aBrowserThatDidNotOpenIsNotToldAsOpened() =
        runBlocking {
            buildActivity(Activity::class.java).setup()
            var opened = 0
            assertEquals(OpenResult.NO_BROWSER, opener.open(PAGE) { opened++ })
            assertEquals(0, opened)
        }

    /** The app's own attempts, on a phone without a browser: nothing is sent anywhere. */
    @Test
    fun theAppsAttemptsTakeItsOwnTasksPhoneAndGiveItBack() {
        buildActivity(Activity::class.java).setup()
        val runs = AppSignIns.of(app)
        assertSame(runs, AppSignIns.of(buildActivity(Activity::class.java).get()))

        runs.start()
        assertEquals(SignInRun.Working, runs.state.value)
        assertNull("the tasks' slot is taken", Tasks.of(app).holdForSignIn())

        val deadline = System.nanoTime() + DEADLINE_NS
        while (runs.state.value == SignInRun.Working && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(POLL_MS)
        }
        assertEquals(SignInEnd.NO_BROWSER, (runs.state.value as? SignInRun.Ended)?.end)
        assertNotNull("the tasks' slot is free", Tasks.of(app).holdForSignIn()?.also { it.close() })
    }

    private companion object {
        const val BROWSER = "com.example.browser"
        const val PAGE = "https://signin.example.test/authorize?state=test"
        const val DEADLINE_NS = 30_000_000_000L
        const val POLL_MS = 10L
    }
}
