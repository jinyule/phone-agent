package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.ClientRig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** When a closed server is over ([ToolServer.awaitClosed]): every coroutine it served in has ended. */
@Suppress("InjectDispatcher") // A blocking accept needs a real thread.
class ToolServerClosingTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun stop() {
        scope.cancel()
    }

    @Test
    fun `a closed server is awaited until its accept has returned`() =
        runBlocking {
            val entered = CountDownLatch(1)
            val returns = CountDownLatch(1)
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    override fun accept(): Socket {
                        entered.countDown()
                        returns.await(HOLD_S, TimeUnit.SECONDS)
                        throw IOException("test-closed")
                    }
                }
            val server = HttpRig(scope, ClientRig(scope)).server(bind = { listening })
            server.start(scope)
            assertTrue(entered.await(HOLD_S, TimeUnit.SECONDS), "accepting")
            server.close()
            val closed = scope.async { server.awaitClosed() }
            delay(SETTLE_MS)
            assertFalse(closed.isCompleted, "awaited while accepting has not returned")
            returns.countDown()
            withTimeoutOrNull(HOLD_S.seconds) { closed.await() }
            assertTrue(closed.isCompleted, "over once accepting returned")
            assertTrue(listening.isClosed)
        }

    @Test
    fun `a server never started is over at once`() =
        runBlocking {
            val server = HttpRig(scope, ClientRig(scope)).server()
            assertNotNull(withTimeoutOrNull(AT_ONCE_MS) { server.awaitClosed() })
        }
}

/** How long a test waits at most for what it holds. */
private const val HOLD_S = 10L

/** Time enough for what returns at once. */
private const val AT_ONCE_MS = 1_000L

/** Long enough for a server to have been taken as closed, had it not waited. */
private const val SETTLE_MS = 300L
