package dev.phoneagent.app.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.AndroidRuntimeException
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import androidx.core.net.toUri
import dev.phoneagent.app.service.vouchForUser

/**
 * Opens web pages the user must see in their own browser: ChatGPT sign-in and the usage page.
 * Only the user's default browser opens them, always named by package, so no app that claims the
 * page's links and no browser the user did not choose receives the address: in a Custom Tab when
 * the browser supports them, otherwise in the browser itself. Never a WebView, and never a
 * `mayLaunchUrl` warm-up. Addresses are never logged: they can carry a sign-in hint.
 */
internal class BrowserPages(
    private val context: Context,
) {
    /**
     * What this phone has: its browsers, the default one, and which of them support Custom Tabs. A
     * browser opens `http` links as well as `https` ones, as the system's browser role requires: an
     * app that opens only `https` links is no browser, even when it is the only one there. Only an
     * exported activity counts, for the role as for a link from this app, which could not start
     * another app's private one.
     */
    fun facts(): BrowserFacts {
        val packages = context.packageManager
        val default = defaultFor(packages, HTTPS)?.takeIf { it == defaultFor(packages, HTTP) }
        val httpHandlers = handlersOf(packages, HTTP).toHashSet()
        val browsers = handlersOf(packages, HTTPS).filter { it in httpHandlers }
        val customTabs = browsers.filterTo(HashSet()) { hasCustomTabs(packages, it) }
        return BrowserFacts(default, browsers, customTabs)
    }

    private fun defaultFor(
        packages: PackageManager,
        scheme: String,
    ): String? =
        packages
            .resolveActivity(browse(scheme), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo
            ?.takeIf { it.exported }
            ?.packageName

    private fun handlersOf(
        packages: PackageManager,
        scheme: String,
    ): List<String> =
        packages
            .queryIntentActivities(browse(scheme), PackageManager.MATCH_ALL)
            .filter { it.activityInfo.exported }
            .map { it.activityInfo.packageName }
            .distinct()

    /** Opens [page] from [activity] on the route [facts] give; see [OpenResult]. */
    fun open(
        activity: Context,
        page: Uri,
        facts: BrowserFacts = facts(),
    ): OpenResult =
        when (val route = routeOf(facts, context.packageName)) {
            BrowserRoute.NoBrowser -> OpenResult.NO_BROWSER
            BrowserRoute.NoDefault -> OpenResult.NO_DEFAULT_BROWSER
            is BrowserRoute.CustomTab -> started(activity, route.pkg, customTab(route.pkg, page))
            is BrowserRoute.FullBrowser -> started(activity, route.pkg, fullBrowser(route.pkg, page))
        }

    private fun customTab(
        pkg: String,
        page: Uri,
    ): Intent =
        CustomTabsIntent
            .Builder()
            .build()
            .intent
            .setPackage(pkg)
            .setData(page)

    private fun fullBrowser(
        pkg: String,
        page: Uri,
    ): Intent = Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg)

    /** Starts [intent] in the browser [pkg], as this app's start for the user ([vouchForUser]) unless it fails. */
    private fun started(
        activity: Context,
        pkg: String,
        intent: Intent,
    ): OpenResult {
        val takeBack = vouchForUser(pkg)
        var result = OpenResult.LAUNCH_FAILED
        try {
            result = attempted(activity, intent)
        } finally {
            if (result != OpenResult.OPENED) takeBack()
        }
        return result
    }

    /**
     * Starts [intent]; [OpenResult.LAUNCH_FAILED] when the system cannot or will not. The failures
     * are logged by class only: their messages hold the intent, and with it the page.
     */
    private fun attempted(
        activity: Context,
        intent: Intent,
    ): OpenResult =
        try {
            activity.startActivity(intent)
            OpenResult.OPENED
        } catch (gone: ActivityNotFoundException) {
            // The browser went away (uninstalled, disabled) between the lookup and the start.
            Log.w(TAG, "browser did not start: ${gone.javaClass.name}")
            OpenResult.LAUNCH_FAILED
        } catch (refused: SecurityException) {
            // The browser's activity is not exported to this app.
            Log.w(TAG, "browser did not start: ${refused.javaClass.name}")
            OpenResult.LAUNCH_FAILED
        } catch (notStarted: AndroidRuntimeException) {
            // The system did not start it (START_CANCELED, or a result this release does not know).
            Log.w(TAG, "browser did not start: ${notStarted.javaClass.name}")
            OpenResult.LAUNCH_FAILED
        }

    private fun hasCustomTabs(
        packages: PackageManager,
        pkg: String,
    ): Boolean =
        packages
            .queryIntentServices(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION).setPackage(pkg), 0)
            .isNotEmpty()
}

/**
 * What [BrowserPages.facts] found.
 *
 * @property default the package `https` and `http` links both open in without asking, or `null`;
 *   when the user has chosen none, this is the system's chooser, which is no browser.
 * @property browsers the packages that open any `https` link and any `http` link.
 * @property customTabs the [browsers] with a Custom Tabs service.
 */
internal class BrowserFacts(
    val default: String?,
    val browsers: List<String>,
    val customTabs: Set<String>,
)

/** Where a page opens. */
internal sealed interface BrowserRoute {
    /** In a Custom Tab of [pkg], the default browser. */
    data class CustomTab(
        val pkg: String,
    ) : BrowserRoute

    /** In [pkg] itself, the default browser, which has no Custom Tabs. */
    data class FullBrowser(
        val pkg: String,
    ) : BrowserRoute

    /** Browsers are installed but none is the default: the user picks one in the system settings. */
    data object NoDefault : BrowserRoute

    /** No browser at all. */
    data object NoBrowser : BrowserRoute
}

/**
 * The route [facts] give a page, never to [self]. A default that is not one of the browsers (the
 * system's chooser, or [self]) is no default: the page is never handed to whatever resolves it.
 */
internal fun routeOf(
    facts: BrowserFacts,
    self: String,
): BrowserRoute {
    val browsers = facts.browsers.filter { it != self }
    val default = facts.default?.takeIf { it in browsers }
    return when {
        browsers.isEmpty() -> BrowserRoute.NoBrowser
        default == null -> BrowserRoute.NoDefault
        default in facts.customTabs -> BrowserRoute.CustomTab(default)
        else -> BrowserRoute.FullBrowser(default)
    }
}

/** How [BrowserPages.open] ended. */
internal enum class OpenResult {
    /** The browser was started; the page is up to it now. */
    OPENED,

    /** This phone has no browser. */
    NO_BROWSER,

    /** Browsers are installed but none is the default; nothing was started. */
    NO_DEFAULT_BROWSER,

    /** The default browser did not start. */
    LAUNCH_FAILED,
}

/**
 * Any link of [scheme]: what a browser opens and an app that claims only its own site does not.
 * Resolving the page itself would let such an app count as a browser for that page.
 */
private fun browse(scheme: String): Intent =
    Intent(Intent.ACTION_VIEW, "$scheme://".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)

private const val HTTPS = "https"
private const val HTTP = "http"

private const val TAG = "PhoneAgentBrowser"
