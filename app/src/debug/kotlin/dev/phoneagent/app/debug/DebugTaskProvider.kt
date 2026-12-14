package dev.phoneagent.app.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Debug-only entry for answering the app's task from a computer, the way its user would, so eval
 * runs need not tap the UI:
 *
 * ```
 * adb shell content read --uri content://dev.phoneagent.debug.task/prompt
 * adb shell content call --uri content://dev.phoneagent.debug.task --method answer \
 *   --arg '{"task":"…","id":"…","reply":"approve"}'
 * adb shell content read --uri content://dev.phoneagent.debug.task/apps
 * ```
 *
 * `prompt` prints the current task and the prompt it waits on ([PromptReport]); `answer` hands
 * the reply of an [AnswerRequest] to `TaskController.answer`, the entry the chat's buttons use,
 * once the task it names is the current one (checked in the same step on the main thread), and
 * returns `outcome` ([AnswerOutcome]): the provider checks only the caller and the request's form,
 * a reply the prompt does not fit is the task's to refuse. `apps` prints `AppCatalog.apps`
 * ([AppsReport]), the apps' names adb cannot read.
 *
 * Exported because the shell cannot reach an unexported provider; DUMP in the manifest keeps
 * ordinary apps out of `prompt` and `apps`. `call` is not covered by a provider's permissions, so
 * every path and the call check that the caller is uid 2000. Only in debug builds: the release unit
 * tests check that no `dev.phoneagent.app.debug` component or class ships.
 */
class DebugTaskProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        requireShell(uri.lastPathSegment)
        if ('w' in mode) throw FileNotFoundException("this path is read-only")
        val context = checkNotNull(context) { "provider not attached" }
        return when (uri.lastPathSegment) {
            PROMPT -> {
                val prompt = DebugTasks.prompt(context)
                source { prompt }
            }

            APPS -> {
                source { DebugTasks.apps(context) }
            }

            else -> {
                throw FileNotFoundException("unknown path; use $PROMPT or $APPS")
            }
        }
    }

    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle {
        requireShell(method)
        require(method == ANSWER) { "unknown method; use $ANSWER" }
        val context = checkNotNull(context) { "provider not attached" }
        return Bundle().apply { putString(OUTCOME, DebugTasks.answer(context, arg).wire) }
    }

    private fun requireShell(what: String?) {
        val uid = Binder.getCallingUid()
        if (uid != DebugModelConfigProvider.SHELL_UID) {
            Log.w(TAG, "refused $what from uid $uid")
            throw SecurityException("only the shell may read or answer the task")
        }
    }

    /** A pipe the caller reads [text] from, written on a thread of its own. */
    private fun source(text: () -> String): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createReliablePipe()
        thread(name = "debug-task-reply") {
            try {
                ParcelFileDescriptor
                    .AutoCloseOutputStream(write)
                    .use { it.write((text() + "\n").toByteArray(Charsets.UTF_8)) }
            } catch (e: IOException) {
                // The reader went away.
                Log.w(TAG, "could not write the reply (${e.javaClass.name})")
            }
        }
        return read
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

    internal companion object {
        const val PROMPT = "prompt"
        const val APPS = "apps"
        const val ANSWER = "answer"
        const val OUTCOME = "outcome"
        private const val TAG = "PhoneAgentDebugTask"
    }
}
