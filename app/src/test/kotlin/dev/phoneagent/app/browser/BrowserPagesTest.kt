package dev.phoneagent.app.browser

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.SystemClock
import android.util.AndroidRuntimeException
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.app.service.connectedHost
import dev.phoneagent.app.service.vouchesFor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(AndroidJUnit4::class)
class BrowserPagesTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val controller: ActivityController<Activity> = Robolectric.buildActivity(Activity::class.java).setup()
    private val activity: Activity = controller.get()
    private val helper = FakeHelperCore(pid = 4242)

    @After
    fun close() {
        AgentAccessibility.host.value?.let(AgentAccessibility::detach)
        controller.close()
    }

    @Test
    fun theDefaultBrowserWithCustomTabsGetsACustomTabPinnedToIt() {
        assertEquals(
            BrowserRoute.CustomTab(CHROME),
            routeOf(BrowserFacts(CHROME, listOf(CHROME, FIREFOX), setOf(CHROME, FIREFOX)), SELF),
        )
    }

    @Test
    fun theCustomTabGoesToTheDefaultBrowserWhereverItIsListed() {
        assertEquals(
            BrowserRoute.CustomTab(FIREFOX),
            routeOf(BrowserFacts(FIREFOX, listOf(CHROME, FIREFOX), setOf(CHROME, FIREFOX)), SELF),
        )
    }

    @Test
    fun theDefaultBrowserWithoutCustomTabsGetsTheFullBrowserPinnedToIt() {
        assertEquals(
            BrowserRoute.FullBrowser(FIREFOX),
            routeOf(BrowserFacts(FIREFOX, listOf(CHROME, FIREFOX), setOf(CHROME)), SELF),
        )
    }

    @Test
    fun withoutADefaultTheUserPicksOneInTheSystemSettings() {
        assertEquals(
            BrowserRoute.NoDefault,
            routeOf(BrowserFacts(null, listOf(CHROME, FIREFOX), setOf(CHROME)), SELF),
        )
    }

    @Test
    fun aDefaultThatIsNoBrowserIsNoDefault() {
        assertEquals(
            BrowserRoute.NoDefault,
            routeOf(BrowserFacts(RESOLVER, listOf(CHROME, FIREFOX), setOf(CHROME)), SELF),
        )
    }

    @Test
    fun withoutBrowsersThereIsNone() {
        assertEquals(BrowserRoute.NoBrowser, routeOf(BrowserFacts(null, emptyList(), emptySet()), SELF))
    }

    @Test
    fun thisAppIsNeverTheBrowser() {
        assertEquals(BrowserRoute.NoBrowser, routeOf(BrowserFacts(SELF, listOf(SELF), setOf(SELF)), SELF))
        assertEquals(
            BrowserRoute.NoDefault,
            routeOf(BrowserFacts(SELF, listOf(SELF, CHROME), setOf(SELF, CHROME)), SELF),
        )
    }

    @Test
    fun factsListBrowsersAndWhichOfThemHaveCustomTabs() {
        browser(CHROME, customTabs = true)
        browser(FIREFOX, customTabs = false)

        val facts = BrowserPages(app).facts()

        assertEquals(setOf(CHROME, FIREFOX), facts.browsers.toSet())
        assertEquals(setOf(CHROME), facts.customTabs)
        assertTrue(facts.default in facts.browsers)
    }

    @Test
    fun anAppThatOnlyOpensItsOwnSiteIsNoBrowser() {
        appLink("com.example.signin", host = "auth.openai.com")
        browser(CHROME, customTabs = true)

        val facts = BrowserPages(app).facts()

        assertEquals(listOf(CHROME), facts.browsers)
        assertEquals(CHROME, facts.default)
    }

    @Test
    fun anAppThatViewsLinksButIsNotBrowsableIsNoBrowser() {
        val packages = shadowOf(app.packageManager)
        val component = ComponentName("com.example.viewer", "com.example.viewer.View")
        packages.addActivityIfNotPresent(component).exported = true
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("https")
            },
        )
        browser(FIREFOX, customTabs = false)

        assertEquals(listOf(FIREFOX), BrowserPages(app).facts().browsers)
    }

    @Test
    fun aBrowserThatALinkCannotStartIsNoDefault() {
        // Its filter has no CATEGORY_DEFAULT, so no implicit intent starts it, named by package or not.
        browser(FIREFOX, customTabs = false, startedByLinks = false)

        val facts = BrowserPages(app).facts()

        assertEquals(listOf(FIREFOX), facts.browsers)
        assertNull(facts.default)
        assertEquals(OpenResult.NO_DEFAULT_BROWSER, BrowserPages(app).open(activity, PAGE))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aSoleAppThatOpensOnlyHttpsLinksIsNoBrowserAndGetsNothing() {
        // No browser role: the system's browser role asks for http links too.
        linkHandler(HTTPS_ONLY, "https")

        assertEquals(OpenResult.NO_BROWSER, BrowserPages(app).open(activity, PAGE))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aSoleAppThatOpensHttpAndHttpsLinksIsTheBrowser() {
        // On a phone it holds the browser role as its only candidate.
        linkHandler(WEB, "http", "https")

        assertEquals(OpenResult.OPENED, BrowserPages(app).open(activity, PAGE))
        assertEquals(WEB, shadowOf(activity).nextStartedActivity?.`package`)
    }

    @Test
    fun anAppWhoseLinkActivityOthersCannotStartIsNoBrowserAndGetsNothing() {
        // Not exported: an intent from this app could not start it, so it is no candidate either.
        linkHandler(PRIVATE_LINKS, "http", "https", exported = false)

        val facts = BrowserPages(app).facts()

        assertEquals(emptyList<String>(), facts.browsers)
        assertNull(facts.default)
        assertEquals(OpenResult.NO_BROWSER, BrowserPages(app).open(activity, PAGE))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aBrowserThatHttpLinksDoNotOpenInIsNoDefault() {
        // Registered first, so http links resolve to it and https links to the only browser.
        linkHandler(HTTP_ONLY, "http")
        browser(FIREFOX, customTabs = false)

        val facts = BrowserPages(app).facts()

        assertEquals(listOf(FIREFOX), facts.browsers)
        assertNull(facts.default)
        assertEquals(OpenResult.NO_DEFAULT_BROWSER, BrowserPages(app).open(activity, PAGE))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aCustomTabIsSentToTheDefaultBrowserOnly() {
        browser(CHROME, customTabs = true)

        assertEquals(OpenResult.OPENED, BrowserPages(app).open(activity, PAGE))

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(PAGE, started.data)
        assertEquals(CHROME, started.`package`)
        assertTrue(started.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    @Test
    fun aBrowserWithoutCustomTabsGetsAPlainViewPinnedToIt() {
        browser(FIREFOX, customTabs = false)

        assertEquals(OpenResult.OPENED, BrowserPages(app).open(activity, PAGE))

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(PAGE, started.data)
        assertEquals(FIREFOX, started.`package`)
        assertTrue(started.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue(!started.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    @Test
    fun withoutABrowserNothingStarts() {
        assertEquals(OpenResult.NO_BROWSER, BrowserPages(app).open(activity, PAGE))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun withoutADefaultNothingStarts() {
        val facts = BrowserFacts(RESOLVER, listOf(CHROME, FIREFOX), setOf(CHROME))

        assertEquals(OpenResult.NO_DEFAULT_BROWSER, BrowserPages(app).open(activity, PAGE, facts))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aBrowserThatDoesNotStartIsALaunchFailureNamingNoPage() {
        val facts = BrowserFacts(CHROME, listOf(CHROME), setOf(CHROME))
        val failures =
            listOf(ActivityNotFoundException("no $PAGE"), SecurityException("$PAGE"), AndroidRuntimeException("$PAGE"))
        ShadowLog.clear()

        for (failure in failures) {
            val refusing = RefusingActivity(failure)
            assertEquals(OpenResult.LAUNCH_FAILED, BrowserPages(app).open(refusing, PAGE, facts))
        }

        assertTrue(ShadowLog.getLogs().none { TOKEN in "${it.msg} ${it.throwable}" })
    }

    @Test
    fun anUnexpectedFailurePropagates() {
        val refusing = RefusingActivity(IllegalStateException("not a start failure"))

        assertThrows(IllegalStateException::class.java) {
            BrowserPages(app).open(refusing, PAGE, BrowserFacts(CHROME, listOf(CHROME), setOf(CHROME)))
        }
    }

    @Test
    fun openingLogsNoPage() {
        browser(CHROME, customTabs = true)
        ShadowLog.clear()

        BrowserPages(app).open(activity, PAGE)

        assertTrue(ShadowLog.getLogs().none { TOKEN in "${it.msg} ${it.throwable}" })
    }

    @Test
    fun theBrowserOpenedIsThisAppsStartForTheUserFromBeforeItStarts() {
        for (tabs in listOf(true, false)) {
            val host = connectedHost()
            val before = SystemClock.uptimeMillis()
            // The page comes up while its start runs: a start told once it returned would not cover it.
            val slow =
                object : ContextWrapper(app) {
                    override fun startActivity(intent: Intent?) = ShadowSystemClock.advanceBy(Duration.ofMillis(500))
                }
            val facts = BrowserFacts(CHROME, listOf(CHROME), if (tabs) setOf(CHROME) else emptySet())

            assertEquals(OpenResult.OPENED, BrowserPages(app).open(slow, PAGE, facts))

            assertFalse("another app, tabs: $tabs", host.vouchesFor(FIREFOX, before + 250, 0, helper))
            assertTrue("the browser, tabs: $tabs", host.vouchesFor(CHROME, before + 250, 1, helper))
        }
    }

    @Test
    fun aBrowserThatDidNotStartIsVouchedForNoMore() {
        val failures =
            listOf(
                ActivityNotFoundException("gone"),
                SecurityException("refused"),
                AndroidRuntimeException("canceled"),
                IllegalStateException("not a start failure"),
            )
        val vouched =
            failures.map { failure ->
                val host = connectedHost()
                val before = SystemClock.uptimeMillis()
                try {
                    BrowserPages(app).open(
                        RefusingActivity(failure),
                        PAGE,
                        BrowserFacts(CHROME, listOf(CHROME), setOf(CHROME)),
                    )
                } catch (expected: IllegalStateException) {
                    // The last failure goes on to the caller.
                    assertEquals(failures.last(), expected)
                }
                host.vouchesFor(CHROME, before, 0, helper)
            }
        assertEquals(failures.map { false }, vouched)
    }

    private fun browser(
        pkg: String,
        customTabs: Boolean,
        startedByLinks: Boolean = true,
    ) {
        val packages = shadowOf(app.packageManager)
        val component = ComponentName(pkg, "$pkg.Browser")
        packages.addActivityIfNotPresent(component).exported = true
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                if (startedByLinks) addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("http")
                addDataScheme("https")
            },
        )
        if (customTabs) {
            val service = ComponentName(pkg, "$pkg.Tabs")
            packages.addServiceIfNotPresent(service)
            packages.addIntentFilterForService(service, IntentFilter(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION))
        }
    }

    /** An app whose links filter takes [schemes] for any host, and links start it unless not [exported]. */
    private fun linkHandler(
        pkg: String,
        vararg schemes: String,
        exported: Boolean = true,
    ) {
        val packages = shadowOf(app.packageManager)
        val component = ComponentName(pkg, "$pkg.Links")
        packages.addActivityIfNotPresent(component).exported = exported
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                schemes.forEach(::addDataScheme)
            },
        )
    }

    private fun appLink(
        pkg: String,
        host: String,
    ) {
        val packages = shadowOf(app.packageManager)
        val component = ComponentName(pkg, "$pkg.Link")
        packages.addActivityIfNotPresent(component).exported = true
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                addDataAuthority(host, null)
            },
        )
    }

    /** An activity whose every start throws [failure], as a ROM or a vanished browser would. */
    private class RefusingActivity(
        private val failure: RuntimeException,
    ) : Activity() {
        override fun startActivity(intent: Intent?): Unit = throw failure

        override fun startActivity(
            intent: Intent?,
            options: android.os.Bundle?,
        ): Unit = throw failure
    }

    private companion object {
        const val SELF = "dev.phoneagent"
        const val CHROME = "com.android.chrome"
        const val FIREFOX = "org.mozilla.firefox"
        const val RESOLVER = "android"
        const val WEB = "com.example.web"
        const val HTTPS_ONLY = "com.example.securelinks"
        const val HTTP_ONLY = "com.example.plainlinks"
        const val PRIVATE_LINKS = "com.example.privatelinks"
        const val TOKEN = "page-marker-7c1e"
        val PAGE: Uri = Uri.parse("https://auth.example.test/authorize?state=$TOKEN")
    }
}
