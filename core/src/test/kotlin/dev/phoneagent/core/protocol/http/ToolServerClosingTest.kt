package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.ClientRig
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * A server closing: when it is over ([ToolServer.awaitClosed]) every coroutine it served in has
 * ended, and every socket it accepted is closed, also one accepted as it closes.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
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
    fun `a socket accepted as the server closes is closed, though its connection never started`() =
        runTest(timeout = 10.seconds) {
            val accepted = FakeSocket()
            lateinit var server: ToolServer
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    override fun accept(): Socket {
                        if (isClosed) throw IOException("test-closed")
                        server.close()
                        return accepted
                    }
                }
            // The server's scope and its IO on dispatchers of their own, as in the app.
            val lane = StandardTestDispatcher(testScheduler)
            val io = StandardTestDispatcher(testScheduler)
            val rig = HttpRig(this, ClientRig(this))
            val host = ToolServer.Host(rig.time, io, ToolServerEvents()) { listening }
            server = ToolServer(rig.config, rig.tokens, rig.dispatcher, rig.client.tasks, host)
            server.start(CoroutineScope(lane + SupervisorJob(backgroundScope.coroutineContext.job)))
            runCurrent()
            assertTrue(listening.isClosed)
            assertTrue(accepted.isClosed, "closed by the server")
        }

    @Test
    fun `a socket accepted as the server closes is closed, on the server's own threads`() =
        runBlocking {
            val accepted = FakeSocket()
            lateinit var server: ToolServer
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    override fun accept(): Socket {
                        if (isClosed) throw IOException("test-closed")
                        server.close()
                        return accepted
                    }
                }
            // Started in a scope on Dispatchers.IO, its IO on the server host's own view of it.
            server = HttpRig(scope, ClientRig(scope)).server(bind = { listening })
            server.start(CoroutineScope(Dispatchers.IO + SupervisorJob(scope.coroutineContext.job)))
            assertNotNull(withTimeoutOrNull(HOLD_S.seconds) { server.awaitClosed() }, "over")
            assertTrue(accepted.closed.await(HOLD_S, TimeUnit.SECONDS), "closed by the server")
        }

    @Test
    fun `a server whose scope is cancelled accepts no more, and closes what it accepted`() =
        runTest(timeout = 10.seconds) {
            val accepted = FakeSocket()
            var accepts = 0
            val lane = StandardTestDispatcher(testScheduler)
            val parent = CoroutineScope(lane + SupervisorJob(backgroundScope.coroutineContext.job))
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    override fun accept(): Socket {
                        accepts++
                        if (accepts == 1) {
                            parent.cancel()
                            return accepted
                        }
                        close()
                        throw IOException("test-closed")
                    }
                }
            val io = StandardTestDispatcher(testScheduler)
            val rig = HttpRig(this, ClientRig(this))
            val host = ToolServer.Host(rig.time, io, ToolServerEvents()) { listening }
            val server = ToolServer(rig.config, rig.tokens, rig.dispatcher, rig.client.tasks, host)
            server.start(parent)
            runCurrent()
            assertTrue(accepted.isClosed, "closed by the server")
            assertEquals(1, accepts, "no accept once the scope is cancelled")
        }

    @Test
    fun `a socket whose connection cannot be set up is closed all the same`() =
        runTest(timeout = 10.seconds) {
            val broken = BrokenSocket()
            val failures = mutableListOf<Throwable>()
            var handed = false
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    override fun accept(): Socket {
                        if (handed) close()
                        if (isClosed) throw IOException("test-closed")
                        handed = true
                        return broken
                    }
                }
            val lane = StandardTestDispatcher(testScheduler)
            val rig = HttpRig(this, ClientRig(this))
            val host = ToolServer.Host(rig.time, lane, ToolServerEvents()) { listening }
            val server = ToolServer(rig.config, rig.tokens, rig.dispatcher, rig.client.tasks, host)
            val caught = CoroutineExceptionHandler { _, failure -> failures += failure }
            server.start(CoroutineScope(lane + caught + SupervisorJob(backgroundScope.coroutineContext.job)))
            runCurrent()
            assertTrue(broken.isClosed, "closed by the server")
            assertEquals(listOf("test-reset"), failures.map { it.message }, "the failure told, as before")
        }

    @Test
    fun `a server whose socket fails to close is closed all the same`() =
        runTest(timeout = 10.seconds) {
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    // Open, a failed accept is waited out on virtual time; closed, accepting ends.
                    override fun accept(): Socket = throw IOException("test-accept-failed")

                    override fun close() {
                        super.close()
                        throw IOException("test-close-failed")
                    }
                }
            val lane = StandardTestDispatcher(testScheduler)
            val rig = HttpRig(this, ClientRig(this))
            val host = ToolServer.Host(rig.time, lane, ToolServerEvents()) { listening }
            val server = ToolServer(rig.config, rig.tokens, rig.dispatcher, rig.client.tasks, host)
            server.start(CoroutineScope(lane + SupervisorJob(backgroundScope.coroutineContext.job)))
            runCurrent()
            val failed = runCatching { server.close() }.exceptionOrNull()
            assertNull(failed, "close does not throw")
            val closed = async { server.awaitClosed() }
            runCurrent()
            assertTrue(closed.isCompleted, "over: its scope cancelled all the same")
        }

    @Test
    fun `a server whose socket fails to close otherwise than by IO is closed all the same`() =
        runTest(timeout = 10.seconds) {
            val listening =
                object : ServerSocket() {
                    override fun getLocalSocketAddress(): SocketAddress =
                        InetSocketAddress(InetAddress.getLoopbackAddress(), ToolServerConfig.DEFAULT_PORT)

                    // Open, a failed accept is waited out on virtual time; closed, accepting ends.
                    override fun accept(): Socket = throw IOException("test-accept-failed")

                    override fun close() {
                        super.close()
                        throw CloseFailure()
                    }
                }
            val lane = StandardTestDispatcher(testScheduler)
            val rig = HttpRig(this, ClientRig(this))
            val host = ToolServer.Host(rig.time, lane, ToolServerEvents()) { listening }
            val server = ToolServer(rig.config, rig.tokens, rig.dispatcher, rig.client.tasks, host)
            server.start(CoroutineScope(lane + SupervisorJob(backgroundScope.coroutineContext.job)))
            runCurrent()
            val failed = runCatching { server.close() }.exceptionOrNull()
            assertTrue(failed is CloseFailure, "not an IOException: thrown, not hidden ($failed)")
            val closed = async { server.awaitClosed() }
            runCurrent()
            assertTrue(closed.isCompleted, "over: its scope cancelled all the same")
        }

    /** A failure closing a socket that is no [IOException]. */
    private class CloseFailure : RuntimeException("test-close-failed")

    /** A client socket whose input cannot be had. */
    private class BrokenSocket : Socket() {
        override fun getInputStream(): InputStream = throw IOException("test-reset")

        override fun setSoTimeout(timeout: Int) = Unit
    }

    /** A client socket that sends nothing and keeps what it is sent. */
    private class FakeSocket : Socket() {
        private val sent = ByteArrayOutputStream()

        /** Counted down once closed. */
        val closed = CountDownLatch(1)

        override fun close() {
            super.close()
            closed.countDown()
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getOutputStream(): OutputStream = sent

        override fun setSoTimeout(timeout: Int) = Unit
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
