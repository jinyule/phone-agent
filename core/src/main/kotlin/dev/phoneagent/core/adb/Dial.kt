package dev.phoneagent.core.adb

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * How this package's sockets reach a port: a TCP connect within a timeout. Production code always
 * dials with [TCP_DIAL]; only tests pass another, to get a refused connection that nothing else on
 * the machine can turn into an answer by taking the port.
 */
internal fun interface Dial {
    /** Connects [socket] to [address] within [timeoutMs] milliseconds, or throws why not. Blocks. */
    @Throws(IOException::class)
    fun connect(
        socket: Socket,
        address: InetSocketAddress,
        timeoutMs: Int,
    )
}

/** [Socket.connect]. */
internal val TCP_DIAL: Dial = Dial { socket, address, timeoutMs -> socket.connect(address, timeoutMs) }
