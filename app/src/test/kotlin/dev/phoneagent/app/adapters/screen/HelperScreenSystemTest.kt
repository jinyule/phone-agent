package dev.phoneagent.app.adapters.screen

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.ScreenUnavailableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import dev.phoneagent.privileged.StartResult as HelperStart

/** Starts on the agent display through the helper (WP14 design §3.6), with its results in English. */
@RunWith(AndroidJUnit4::class)
class HelperScreenSystemTest {
    private val helper = FakeHelperCore()
    private val base = TestSystem()
    private val started = ArrayList<String>()

    /** What the base system resolves an intent without a package to; `null`: nothing handles it. */
    private var resolves: String? = "com.browser"

    private val system =
        HelperScreenSystem(
            object : ScreenSystem by base {
                override fun resolvedPackage(intent: Intent): String? = intent.`package` ?: resolves
            },
            helper,
        ) { started += it }

    private val link = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))

    @Test
    fun anAppIsStartedOnTheDisplayThroughTheHelperWithItsColdFlag() {
        val app = Intent(Intent.ACTION_MAIN).setPackage("com.mail")

        assertEquals(StartResult.Started, system.start(app, displayId = 11, cold = true))

        val (display, sent, cold) = helper.started.single()
        assertEquals(11, display)
        assertEquals("com.mail", sent.`package`)
        assertTrue(cold)
        assertEquals(listOf("com.mail"), started)
    }

    @Test
    fun aLinkGoesToItsDefaultHandlerByName() {
        assertEquals(StartResult.Started, system.start(link, displayId = 11, cold = false))

        assertEquals(
            "com.browser",
            helper.started
                .single()
                .second.`package`,
        )
        assertNull("the caller's intent is left as it was", link.`package`)
        assertEquals(listOf("com.browser"), started)
    }

    @Test
    fun anExplicitComponentIsStartedAsItIs() {
        val component = Intent().setComponent(ComponentName("com.mail", "com.mail.Compose"))

        assertEquals(StartResult.Started, system.start(component, displayId = 11, cold = false))

        assertEquals(
            ComponentName("com.mail", "com.mail.Compose"),
            helper.started
                .single()
                .second.component,
        )
        assertEquals(listOf("com.mail"), started)
    }

    @Test
    fun aLinkWithoutADefaultHandlerOrWithNoneIsNotStarted() {
        resolves = "android"
        val ambiguous = system.start(link, displayId = 11, cold = false)
        resolves = null
        val none = system.start(link, displayId = 11, cold = false)

        assertEquals(
            StartResult.Refused(
                "several apps can open it and none is the default; open one of them with phone_launch app=… instead",
            ),
            ambiguous,
        )
        assertEquals(StartResult.NotFound, none)
        assertEquals(emptyList<Triple<Int, Intent, Boolean>>(), helper.started)
        assertEquals(emptyList<String>(), started)
    }

    @Test
    fun eachHelperResultHasItsOwnOutcome() {
        val expected =
            mapOf(
                HelperStart.OK to StartResult.Started,
                HelperStart.COLD_IGNORED to StartResult.StartedWarm,
                HelperStart.IN_USE_ON_MAIN to
                    StartResult.Refused(
                        "the user has this app open on their screen right now; it cannot be opened in the background",
                    ),
                HelperStart.IN_USE_BY_AGENT to StartResult.Refused("another task is using this app"),
                HelperStart.TASK_ELSEWHERE to
                    StartResult.Refused(
                        "this page of the app reuses its one task, which may be open outside the background display " +
                            "(on the user's screen or in their recent apps), so it was not opened here; " +
                            "ask the user (ask_user) to swipe the app away in their recent apps, " +
                            "which closes it there, then try phone_launch again; " +
                            "if they cannot, end_not_done(cause=blocked) with a summary of why",
                    ),
                HelperStart.NOT_FOUND to StartResult.NotFound,
                HelperStart.LOCKED to
                    StartResult.Refused("the phone is locked; nothing is opened while the user is away"),
                HelperStart.REFUSED to
                    StartResult.Refused(
                        "the helper refused to open it (an internal page of the app, a permission the app lacks, " +
                            "or data that cannot be passed)",
                    ),
                HelperStart.ERROR to StartResult.Refused("opening it failed on this device"),
                99 to StartResult.Refused("opening it failed on this device"),
            )
        val wrong = ArrayList<String>()
        val mutedFor = ArrayList<Int>()
        for ((code, outcome) in expected) {
            helper.startAnswer = code
            started.clear()
            val got = system.start(Intent(Intent.ACTION_MAIN).setPackage("com.mail"), displayId = 11, cold = false)
            if (got != outcome) wrong += "$code: $got"
            if (started.isNotEmpty()) mutedFor += code
        }

        assertEquals(emptyList<String>(), wrong)
        assertEquals("only what was started is muted", listOf(HelperStart.OK, HelperStart.COLD_IGNORED), mutedFor)
    }

    @Test
    fun aHelperThatIsGoneMakesTheDisplayUnavailable() {
        helper.fail = "gone"

        assertThrows(ScreenUnavailableException::class.java) {
            system.start(Intent(Intent.ACTION_MAIN).setPackage("com.mail"), displayId = 11, cold = false)
        }
        assertEquals(emptyList<String>(), started)
    }
}
