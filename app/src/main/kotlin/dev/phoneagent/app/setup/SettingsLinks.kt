package dev.phoneagent.app.setup

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log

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

            SetupAction.OPEN_DEVELOPER_OPTIONS -> {
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .putExtra(FRAGMENT_ARGS_KEY, WIRELESS_DEBUGGING_KEY)
                    .putExtra(SHOW_FRAGMENT_ARGS, highlighted())
            }

            SetupAction.OPEN_ACCESSIBILITY_SETTINGS -> {
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            }

            SetupAction.OPEN_APP_INFO -> {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            }

            SetupAction.RETRY_LAUNCH -> {
                null
            }
        }

    /**
     * Opens [action]'s page from [context], an activity; the settings home when this phone has no
     * such page. Opens nothing for an action that opens no page, or when not even the settings
     * home can be opened.
     */
    fun open(
        context: Context,
        action: SetupAction,
    ) {
        val wanted = intentFor(action, context.packageName) ?: return
        val intent =
            wanted.takeIf { it.resolveActivity(context.packageManager) != null } ?: Intent(Settings.ACTION_SETTINGS)
        try {
            context.startActivity(intent)
        } catch (noSettings: ActivityNotFoundException) {
            // A ROM without a settings app at all: the screen stays as it is.
            Log.w(TAG, "cannot open ${intent.action} for $action", noSettings)
        }
    }

    private fun highlighted() = Bundle().apply { putString(FRAGMENT_ARGS_KEY, WIRELESS_DEBUGGING_KEY) }
}

private const val TAG = "PhoneAgentSetup"
