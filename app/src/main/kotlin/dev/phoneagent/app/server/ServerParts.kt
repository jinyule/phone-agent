package dev.phoneagent.app.server

import android.content.Context
import android.os.PowerManager
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.http.ToolServer
import kotlinx.coroutines.CoroutineScope
import java.net.InetSocketAddress

/**
 * How each start of the MCP server ([ToolServerHub]) opens the computer's tasks and listens: with
 * the app's launcher, on 127.0.0.1. Tests pass their own, to run the hub on virtual time without a
 * socket, or the computer's tasks with tools of their own.
 */
internal open class ServerParts {
    /** The launcher the computer's tasks open with, given the app's [launcher]. */
    open fun launcher(launcher: AppClientLauncher): ClientLauncher = launcher

    /**
     * Starts [server] listening, serving in [scope]: the address bound. Throws the `IOException`
     * binding failed with.
     */
    open fun listen(
        server: ToolServer,
        scope: CoroutineScope,
    ): InetSocketAddress = server.start(scope)

    /** Stops [server] listening and drops its connections. */
    open fun close(server: ToolServer) {
        server.close()
    }

    /** Returns once [server], closed, has ended every connection ([ToolServer.awaitClosed]). */
    open suspend fun closed(server: ToolServer) {
        server.awaitClosed()
    }

    /** What keeps the CPU up while a start of the server closes: a partial wake lock of [context]'s. */
    open fun closingAwake(context: Context): KeepAwake = WakeLockAwake(context)

    /** Where the user's pause of the computer outlives the process: in [context]'s `noBackupFilesDir`. */
    open fun pauseRecord(context: Context): PauseRecord = PauseRecord(lazy { context.noBackupFilesDir })
}

/** Keeps the CPU up for a while. */
internal interface KeepAwake {
    /** Keeps it up until [release], for [timeoutMs] at most. */
    fun hold(timeoutMs: Long)

    /** Lets it go, when held. */
    fun release()
}

/** [KeepAwake] by a partial wake lock of [context]'s, not reference counted. */
private class WakeLockAwake(
    context: Context,
) : KeepAwake {
    private val lock =
        checkNotNull(context.getSystemService(PowerManager::class.java)) { "no PowerManager" }
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, CLOSING_WAKE_TAG)
            .apply { setReferenceCounted(false) }

    override fun hold(timeoutMs: Long) {
        lock.acquire(timeoutMs)
    }

    override fun release() {
        if (lock.isHeld) lock.release()
    }
}

private const val CLOSING_WAKE_TAG = "PhoneAgent:closing"
