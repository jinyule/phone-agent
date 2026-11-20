package dev.phoneagent.app.setup

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.AndroidRuntimeException
import android.util.Log
import dev.phoneagent.app.service.AgentAccessibility
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The system settings page behind each [SetupAction] that opens one (design §3, §10.1). Opening one
 * only shows the page: nothing here writes a setting.
 */
internal object SettingsLinks {
    /** The row the developer options highlight: wireless debugging, by its AOSP preference key. */
    const val WIRELESS_DEBUGGING_KEY: String = "toggle_adb_wireless"

    /** Which row of the opened page AOSP Settings highlights, as an extra and in [SHOW_FRAGMENT_ARGS]. */
    const val FRAGMENT_ARGS_KEY: String = ":settings:fragment_args_key"

    /** The arguments AOSP Settings hands the opened page. */
    const val SHOW_FRAGMENT_ARGS: String = ":settings:show_fragment_args"

    /** The page [action] opens for the app [packageName], or `null` for one that opens no page. */
    fun intentFor(
        action: SetupAction,
        packageName: String,
    ): Intent? =
        when (action) {
            SetupAction.OPEN_WIFI_SETTINGS -> {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }

            SetupAction.OPEN_DEVICE_INFO -> {
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
            }

            // Pairing is under wireless debugging, in the developer options (design §2.3 step 3).
            SetupAction.OPEN_DEVELOPER_OPTIONS,
            SetupAction.START_PAIRING,
            SetupAction.RE_PAIR,
            SetupAction.PAIR_IN_APP,
            -> {
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .putExtra(FRAGMENT_ARGS_KEY, WIRELESS_DEBUGGING_KEY)
                    .putExtra(SHOW_FRAGMENT_ARGS, highlighted())
            }

            SetupAction.OPEN_NOTIFICATION_SETTINGS -> {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }

            SetupAction.OPEN_CHANNEL_SETTINGS -> {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, PairingNotifier.CHANNEL)
            }

            SetupAction.OPEN_ACCESSIBILITY_SETTINGS -> {
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            }

            SetupAction.OPEN_APP_INFO -> {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            }

            SetupAction.RETRY_LAUNCH,
            SetupAction.COPY_DIAGNOSTICS,
            SetupAction.START_AUTO_SETUP,
            SetupAction.REOPEN_ACCESSIBILITY,
            SetupAction.REPROBE,
            -> {
                null
            }
        }

    /**
     * Opens [action]'s page from [context], an activity; the settings home when this phone has no
     * such page or it fails to start. Returns `false` when not even the settings home opens, for
     * the screen to tell the user; `true` otherwise, also for an action that opens no page.
     *
     * @throws IllegalArgumentException when [context] is no activity and wraps none: a caller's
     *   bug, which the system would otherwise report as a page that did not start.
     */
    fun open(
        context: Context,
        action: SetupAction,
    ): Boolean {
        requireNotNull(context.activity()) { "settings pages open from an activity, not ${context.javaClass.name}" }
        val wanted = intentFor(action, context.packageName) ?: return true
        val page = wanted.takeIf { it.resolveActivity(context.packageManager) != null }
        return (page != null && started(context, page, action)) ||
            started(context, Intent(Settings.ACTION_SETTINGS), action)
    }

    /**
     * Starts [intent] for [action]; `false` when the system cannot or will not. The start is this
     * app's for the user ([vouch]), taken back when it fails.
     */
    private fun started(
        context: Context,
        intent: Intent,
        action: SetupAction,
    ): Boolean {
        val revoke = vouch(context, intent)
        val opened = attempted(context, intent, action)
        if (!opened) revoke()
        return opened
    }

    /**
     * Tells the accessibility service connected now that this app starts [intent]'s app for the
     * user ([dev.phoneagent.app.adapters.screen.UserTaps.ownLaunch]), timed before the start, so
     * that a task on the background display does not take the page for a spill and move it away.
     * Returns what takes that back. Nothing is told with no service connected, or for an intent
     * no app resolves.
     */
    private fun vouch(
        context: Context,
        intent: Intent,
    ): () -> Unit {
        val taps = AgentAccessibility.host.value?.userTaps ?: return {}
        val app = intent.resolveActivity(context.packageManager)?.packageName
        val launch = app?.let { taps.ownLaunch(SystemClock.uptimeMillis(), it) }
        return { launch?.let(taps::revoke) }
    }

    /**
     * Starts [intent] for [action] as [started] does, without the vouching. The three failures are
     * unrelated classes (each a RuntimeException of its own), so their order changes nothing.
     */
    private fun attempted(
        context: Context,
        intent: Intent,
        action: SetupAction,
    ): Boolean =
        try {
            context.startActivity(intent)
            true
        } catch (gone: ActivityNotFoundException) {
            // Resolved yet gone (disabled meanwhile), or a ROM without a settings app at all.
            Log.w(TAG, "cannot open ${intent.action} for $action", gone)
            false
        } catch (refused: SecurityException) {
            // The page is not exported to apps, or the ROM guards it; started from a tap, it would crash.
            Log.w(TAG, "may not open ${intent.action} for $action", refused)
            false
        } catch (notStarted: AndroidRuntimeException) {
            // The system did not start it (START_CANCELED, or a result this release does not know).
            // Only the class: the message holds the intent.
            Log.w(TAG, "did not open ${intent.action} for $action: ${notStarted.javaClass.name}")
            false
        }

    private fun highlighted() = Bundle().apply { putString(FRAGMENT_ARGS_KEY, WIRELESS_DEBUGGING_KEY) }

    /**
     * The activity this context is, or wraps at any depth; `null` for none, also when the wrappers
     * wrap each other in a loop: the lookup stops at the first one it meets again, by identity.
     */
    private fun Context.activity(): Activity? {
        val met = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
        var at: Context? = this
        while (at is ContextWrapper && met.add(at)) {
            if (at is Activity) return at
            at = at.baseContext
        }
        return null
    }
}

private const val TAG = "PhoneAgentSetup"
