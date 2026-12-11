package dev.phoneagent.app.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log
import dev.phoneagent.app.server.Confirm
import dev.phoneagent.app.server.ShellKeys
import dev.phoneagent.app.server.ShellPairing
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerState
import dev.phoneagent.app.server.resultOf
import dev.phoneagent.app.server.status
import dev.phoneagent.app.server.written

/**
 * Debug-only switches of the MCP server for scripts and eval runs, so an emulator needs no UI:
 *
 * ```
 * adb shell content call --uri content://dev.phoneagent.debug.toolserver --method enable
 * adb shell content call --uri content://dev.phoneagent.debug.toolserver --method confirm --arg refuse
 * adb shell content call --uri content://dev.phoneagent.debug.toolserver --method settings
 * ```
 *
 * - `enable` and `disable` turn the setting on and off ([ShellKeys.RESULT] `ok`, or `storage`
 *   when it could not be written). An `enable` that took adds [ShellKeys.NEEDS_UI] `true` while
 *   the server's service does not run ([ToolServerHub.serving]): a foreground service cannot
 *   start from the background, so the caller opens the computer page (`am start`), which starts it.
 * - `confirm` with `wait` or `refuse`: what a computer's task does with an action that needs
 *   confirming (`invalid_arg` for anything else).
 * - `settings`: [ShellKeys.ENABLED], [ShellKeys.PORT], [ShellKeys.CONFIRM], [ShellKeys.SCREENSHOTS],
 *   [ShellKeys.PAIRED], [ShellKeys.SERVING] and [ShellKeys.STATE] (as the pairing provider's
 *   `status`); settings that cannot be read answer only the state, whether a computer is paired
 *   and whether the service runs.
 * Settings that cannot be read are replaced by the defaults with the change applied.
 *
 * Exported because the shell cannot reach an unexported provider; DUMP in the manifest keeps
 * ordinary apps out, and every call also checks that the caller is uid 2000. What is logged is the
 * method (when it is one of these), the result and the uid, never the argument. Only in debug builds.
 */
class DebugToolServerProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        val uid = Binder.getCallingUid()
        val named = method.takeIf { it in SWITCH_METHODS } ?: "an unknown method"
        if (uid != ShellPairing.SHELL_UID) {
            Log.w(SWITCH_TAG, "refused $named from uid $uid")
            throw SecurityException("only the shell may switch the server")
        }
        val hub = ToolServerHub.of(checkNotNull(context) { "provider not attached" })
        return ServerSwitches(hub).answer(method, arg).also {
            Log.i(SWITCH_TAG, "$named from the shell: ${it.getString(ShellKeys.RESULT) ?: "read"}")
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

/** What the debug provider answers the shell, over [hub]. */
private class ServerSwitches(
    private val hub: ToolServerHub,
) {
    /** The answer to [method] with [arg]. Blocks on file IO. */
    fun answer(
        method: String,
        arg: String?,
    ): Bundle =
        when (method) {
            SWITCH_ENABLE -> enabled()
            SWITCH_DISABLE -> changed { it.copy(enabled = false) }
            SWITCH_CONFIRM -> confirmation(arg)?.let { confirm -> changed { it.copy(confirm = confirm) } } ?: invalid()
            SWITCH_SETTINGS -> settings()
            else -> resultOf(ShellKeys.UNKNOWN_METHOD)
        }

    /** Turns the setting on; once that took, asks for the UI while the server's service does not run. */
    private fun enabled(): Bundle =
        changed { it.copy(enabled = true) }.apply {
            val took = getString(ShellKeys.RESULT) == ShellKeys.OK
            if (took && !hub.serving) putBoolean(ShellKeys.NEEDS_UI, true)
        }

    private fun changed(change: (ToolServerSettings) -> ToolServerSettings): Bundle =
        written { hub.store.update(change) }

    private fun confirmation(arg: String?): Confirm? =
        when (arg) {
            ShellKeys.WAIT -> Confirm.ON_PHONE
            ShellKeys.REFUSE -> Confirm.REFUSE
            else -> null
        }

    private fun invalid(): Bundle = resultOf(ShellKeys.INVALID_ARG)

    private fun settings(): Bundle {
        val shown = status(hub)
        val settings =
            (hub.store.state.value as? ToolServerState.Loaded)?.settings ?: return shown.apply {
                remove(ShellKeys.ENABLED)
                remove(ShellKeys.PORT)
            }
        return shown.apply {
            putInt(ShellKeys.PORT, settings.port)
            putString(
                ShellKeys.CONFIRM,
                if (settings.confirm == Confirm.REFUSE) ShellKeys.REFUSE else ShellKeys.WAIT,
            )
            putBoolean(ShellKeys.SCREENSHOTS, settings.screenshots)
        }
    }
}

private const val SWITCH_TAG = "PhoneAgentDebug"
private const val SWITCH_ENABLE = "enable"
private const val SWITCH_DISABLE = "disable"
private const val SWITCH_CONFIRM = "confirm"
private const val SWITCH_SETTINGS = "settings"
private val SWITCH_METHODS = setOf(SWITCH_ENABLE, SWITCH_DISABLE, SWITCH_CONFIRM, SWITCH_SETTINGS)
