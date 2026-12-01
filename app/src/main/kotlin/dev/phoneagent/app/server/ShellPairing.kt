package dev.phoneagent.app.server

import android.os.Bundle
import android.util.Log
import java.io.IOException

/**
 * What the shell is answered on the server's provider ([ToolServerProvider]), as
 * `content call --uri content://<applicationId>.toolserver --method <method> [--arg <arg>]`:
 * - `status`: [ShellKeys.STATE], [ShellKeys.ENABLED], [ShellKeys.PAIRED], [ShellKeys.SERVING]
 *   and, when known, [ShellKeys.PORT] (the one listened on while listening or paused, else the
 *   setting's);
 * - `pair` with the token's digest (64 lowercase hex digits; a computer keeps the token): replaces
 *   the pairing, so a running server starts anew without the old one's connections;
 * - `unpair`: forgets the pairing.
 * `pair` and `unpair` answer [ShellKeys.RESULT]. Neither turns the server on nor starts its
 * service: the provider is called in the background, where a foreground service cannot start. With
 * the setting on and the service not running (`serving` false), the caller opens the app, which
 * starts it.
 *
 * Only the shell (uid 2000) is answered: anyone else gets a [SecurityException]. What is logged
 * is the method (when it is one of these), the result and the uid, never the argument.
 */
internal class ShellPairing(
    private val hub: ToolServerHub,
) {
    /** The answer to [method] with [arg], called by [uid]. Blocks on file IO. */
    fun answer(
        uid: Int,
        method: String,
        arg: String?,
    ): Bundle {
        val named = method.takeIf { it in METHODS } ?: "an unknown method"
        if (uid != SHELL_UID) {
            Log.w(TAG, "refused $named from uid $uid")
            throw SecurityException("only the shell pairs a computer")
        }
        val answer =
            when (method) {
                METHOD_STATUS -> status(hub)
                METHOD_PAIR -> paired(arg)
                METHOD_UNPAIR -> written { hub.store.unpair() }
                else -> resultOf(ShellKeys.UNKNOWN_METHOD)
            }
        val result = answer.getString(ShellKeys.RESULT) ?: answer.getString(ShellKeys.STATE)
        Log.i(TAG, "$named from the shell: $result")
        return answer
    }

    private fun paired(digest: String?): Bundle =
        try {
            written { hub.store.pair(digest.orEmpty()) }
        } catch (ignoredNotADigest: IllegalArgumentException) {
            // Refused before anything changed; the argument is not logged.
            resultOf(ShellKeys.INVALID_DIGEST)
        }

    companion object {
        /** The shell's uid. */
        const val SHELL_UID: Int = 2000

        const val METHOD_STATUS: String = "status"
        const val METHOD_PAIR: String = "pair"
        const val METHOD_UNPAIR: String = "unpair"

        private val METHODS = setOf(METHOD_STATUS, METHOD_PAIR, METHOD_UNPAIR)
    }
}

/** The keys and the values the server's shell providers answer with: scripts and the eval harness read them. */
internal object ShellKeys {
    const val RESULT: String = "result"
    const val STATE: String = "state"
    const val ENABLED: String = "enabled"
    const val PAIRED: String = "paired"
    const val PORT: String = "port"
    const val SERVING: String = "serving"
    const val NEEDS_UI: String = "needs_ui"
    const val CONFIRM: String = "confirm"
    const val SCREENSHOTS: String = "screenshots"

    const val OK: String = "ok"
    const val STORAGE: String = "storage"
    const val INVALID_DIGEST: String = "invalid_digest"
    const val INVALID_ARG: String = "invalid_arg"
    const val UNKNOWN_METHOD: String = "unknown_method"

    const val WAIT: String = "wait"
    const val REFUSE: String = "refuse"
}

/**
 * The server's state as the shell is told it: [ShellKeys.STATE] (`starting`, `off`,
 * `settings_broken`, `unpaired`, `listening`, `paused`, `port_taken`), [ShellKeys.ENABLED],
 * [ShellKeys.PAIRED], [ShellKeys.SERVING] ([ToolServerHub.serving]) and [ShellKeys.PORT] when
 * known. The state is the hub's while it is served ([ToolServerHub.stateFor]: what was saved and
 * not taken up yet is told as saved), and otherwise what the settings and the pairing say
 * ([unservedState]), as the Computer page shows it. Reads the settings first if they
 * were not.
 */
internal fun status(hub: ToolServerHub): Bundle {
    val loaded = hub.store.state.value as? ToolServerState.Loaded ?: hub.store.load()
    val state = if (hub.serving) hub.stateFor(loaded) else unservedState(loaded)
    val port =
        when (state) {
            is ServerState.Listening -> state.port

            is ServerState.PortTaken -> state.port

            ServerState.Starting,
            ServerState.Off,
            ServerState.SettingsBroken,
            ServerState.Unpaired,
            -> loaded.settings?.port
        }
    return Bundle().apply {
        putString(ShellKeys.STATE, nameOf(state))
        putBoolean(ShellKeys.ENABLED, loaded.settings?.enabled == true)
        putBoolean(ShellKeys.PAIRED, loaded.pairing is Pairing.Paired)
        putBoolean(ShellKeys.SERVING, hub.serving)
        port?.let { putInt(ShellKeys.PORT, it) }
    }
}

/** An answer with [ShellKeys.RESULT] [value] only. */
internal fun resultOf(value: String): Bundle = Bundle().apply { putString(ShellKeys.RESULT, value) }

/** [ShellKeys.RESULT] of [write]: ok, or [ShellKeys.STORAGE] when it could not be written. */
internal fun written(write: () -> Unit): Bundle {
    val result =
        try {
            write()
            ShellKeys.OK
        } catch (failed: IOException) {
            // Nothing changed; only the class is logged (a message may name the app's files).
            Log.w(TAG, "cannot write the server's files (${failed.javaClass.name})")
            ShellKeys.STORAGE
        }
    return resultOf(result)
}

private fun nameOf(state: ServerState): String =
    when (state) {
        ServerState.Starting -> "starting"
        ServerState.Off -> "off"
        ServerState.SettingsBroken -> "settings_broken"
        ServerState.Unpaired -> "unpaired"
        is ServerState.Listening -> if (state.paused) "paused" else "listening"
        is ServerState.PortTaken -> "port_taken"
    }

private const val TAG = "PhoneAgentServer"
