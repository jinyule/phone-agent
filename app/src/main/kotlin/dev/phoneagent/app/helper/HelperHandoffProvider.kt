/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/HelperHub.kt, `HandoffProvider`).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: added the arm and status methods; the calling uid is
 * passed to HelperClient for every method; unknown methods are logged; the USB start script is
 * served to the shell.
 */
package dev.phoneagent.app.helper

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.phoneagent.privileged.handoff.HandoffContract
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Where the shell-uid helper hands its Binder over (`call(attach)`), where the shell arms a nonce
 * (`call(arm)`) or reads the connection state (`call(status)`), and where it reads the USB start
 * script (`content read`, see [openFile]).
 *
 * Exported for the shell; the manifest additionally requires INTERACT_ACROSS_USERS_FULL, which
 * shell holds and ordinary apps cannot. The calling uid is still checked: for the supported calls
 * (attach, arm, status) by [HelperClient], `attach` going through all of its checks, and by
 * [openFile] itself. Any other call, and every other provider method, returns nothing and changes
 * nothing.
 */
class HelperHandoffProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        val context = context ?: return null
        val uid = Binder.getCallingUid()
        val client = HelperClient.of(context)
        return when (method) {
            HandoffContract.METHOD_ATTACH -> {
                client.offer(extras, uid, Binder.getCallingPid())
            }

            HandoffContract.METHOD_ARM -> {
                client.arm(arg, uid)
            }

            HandoffContract.METHOD_STATUS -> {
                client.status(uid)
            }

            else -> {
                Log.w(TAG, "unknown method '$method' from uid $uid")
                null
            }
        }
    }

    /**
     * The USB start script ([UsbStartScript]) for `content read` from the shell, through a pipe.
     * Throws [SecurityException] for every other caller, and [FileNotFoundException] with the reason
     * for any path but `/start-helper.sh` ([UsbStartScript.SCRIPT_PATH]) and any mode but `r`:
     * nothing can be written, and nothing else is served.
     */
    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        val uid = Binder.getCallingUid()
        if (uid != HandoffContract.SHELL_UID) {
            Log.w(TAG, "refused to open a file for uid $uid")
            throw SecurityException("only the shell may read the start script")
        }
        val served = "/${UsbStartScript.SCRIPT_PATH}"
        val refusal =
            when {
                uri.path != served -> "no such file; the start script is $served"
                mode != "r" -> "the start script is read-only"
                else -> null
            }
        if (refusal != null) throw FileNotFoundException(refusal)
        val context = checkNotNull(context) { "provider not attached" }
        return pipeFrom(UsbStartScript(context).render().toByteArray(Charsets.UTF_8))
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

/**
 * The read end of a pipe into which a new thread writes [bytes] and then closes the write end: the
 * reader gets them, then the end of the file. The pipe is made after the thread, so a thread that
 * cannot be made leaves no end open. When the thread does not start, closing each end is attempted
 * separately: an [IOException] from closing one is added to the thread's error as suppressed, and
 * that error is thrown as it was. [start] and [pipe] are replaced in tests.
 */
internal fun pipeFrom(
    bytes: ByteArray,
    start: (Thread) -> Unit = Thread::start,
    pipe: () -> Array<ParcelFileDescriptor> = ParcelFileDescriptor::createPipe,
): ParcelFileDescriptor {
    lateinit var write: ParcelFileDescriptor
    val writer =
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) }
            } catch (e: IOException) {
                // The reader went away; the command runs no copy cut short.
                Log.w(TAG, "could not write the start script (${e.javaClass.name})")
            }
        }, "usb-start-script")
    val (read, writeEnd) = pipe()
    write = writeEnd
    try {
        start(writer)
    } catch (notStarted: OutOfMemoryError) {
        // ART's way of saying it could not create the thread: nothing would write or close the pipe.
        closeAfter(notStarted, read)
        closeAfter(notStarted, write)
        throw notStarted
    }
    return read
}

/** Tries to close [end]; an [IOException] from doing so is added to [failure] as suppressed. */
private fun closeAfter(
    failure: Throwable,
    end: ParcelFileDescriptor,
) {
    try {
        end.close()
    } catch (notClosed: IOException) {
        // The other end is still attempted, and the error that made us close them is the one thrown.
        failure.addSuppressed(notClosed)
    }
}

private const val TAG = "PhoneAgentHelperClient"
