package dev.phoneagent.app.debug

import android.content.Context
import android.net.Uri
import android.os.Bundle

/** The debug server provider's authority for the app id `dev.phoneagent`. */
internal const val DEBUG_SERVER_AUTHORITY = "dev.phoneagent.debug.toolserver"

/** What the debug server provider answers [method] with [arg], key by key. */
internal fun Context.callDebugServer(
    method: String,
    arg: String? = null,
): Map<String, Any?> {
    val answer: Bundle =
        checkNotNull(contentResolver.call(Uri.parse("content://$DEBUG_SERVER_AUTHORITY"), method, arg, null))
    @Suppress("DEPRECATION")
    return answer.keySet().associateWith { answer.get(it) }
}
