package dev.phoneagent.app.server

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
}
