package dev.phoneagent.app.model.setup

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.testing.anthropicAdaptersOn
import dev.phoneagent.core.testing.openAiAdaptersOn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import kotlin.time.Duration.Companion.seconds

/**
 * "Test and save" started on the main thread, as the settings screen starts it, does no socket I/O
 * there: Android refuses network on the main thread (NetworkOnMainThreadException), which the JVM
 * does not, so the client's sockets record every connect, read and write, with the thread and the
 * reply being closed, if any. Each trial's reply has its end held back ([HeldEnds]), so closing it
 * always reads the socket; every case checks which replies were closed with a read, so that it
 * fails rather than passes when no such read happens. What is watched is plain HTTP/1.1 over
 * loopback, with the client's default of not reusing connections.
 */
@RunWith(AndroidJUnit4::class)
class MainThreadSocketsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()
    private val anthropic = FakeAnthropicProvider()
    private val sockets = WatchedSockets()
    private val services by lazy {
        ModelServices(
            temp.newFolder("files"),
            temp.newFolder("no_backup"),
            SoftwareCipher(),
            ProviderChecks(
                openAi = { openAiAdaptersOn(sockets, it).probe() },
                anthropic = { credentials ->
                    val probe = anthropicAdaptersOn(sockets, credentials).probe()
                    AnthropicCheck { profile, model, capabilities, floor ->
                        probe.testAndSave(profile, model, capabilities, contextFloor = floor)
                    }
                },
            ),
        )
    }

    @After
    fun stop() {
        provider.close()
        anthropic.close()
    }

    @Test
    fun chatCompletionsDoNoSocketIoOnTheMainThread() {
        testAndSaveOnTheMainThread(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions", TRIAL_END)
    }

    @Test
    fun responsesDoNoSocketIoOnTheMainThread() {
        testAndSaveOnTheMainThread(ModelProtocol.OPENAI_RESPONSES, "/v1/responses", TRIAL_END)
    }

    @Test
    fun anthropicMessagesDoNoSocketIoOnTheMainThread() {
        testAndSaveOnTheMainThread(
            ModelProtocol.ANTHROPIC_MESSAGES,
            "/v1/messages",
            TRIAL_END,
            gateway = Gateway(anthropic.baseUrl, { anthropic.requests.map { it.path } }, "gateway-main"),
        )
    }

    @Test
    fun aListingCutAtItsLimitIsClosedOffTheMainThreadToo() {
        provider.listing += " ".repeat(OVERSIZED_LISTING_BYTES)
        testAndSaveOnTheMainThread(
            ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            "/v1/chat/completions",
            LISTING_REST,
            TRIAL_END,
        )
    }

    /** Test and save of a [protocol] form for [gateway]; [closed] are the replies whose closing reads the socket. */
    private fun testAndSaveOnTheMainThread(
        protocol: ModelProtocol,
        trialPath: String,
        vararg closed: String,
        gateway: Gateway = Gateway(provider.baseUrl, { provider.requests.map { it.path } }, "main-model"),
    ) {
        check(Looper.getMainLooper().isCurrentThread) { "not on the main thread" }
        provider.holdTrialEnds = true
        anthropic.holdTrialEnds = true
        val form =
            ProviderForm
                .start(null)
                .copy(baseUrl = gateway.baseUrl, apiKey = KEY, mainModel = gateway.model, protocol = protocol)
        val outcome =
            runBlocking {
                withTimeout(TEST_SECONDS.seconds) {
                    services.reload()
                    services.testAndSave(form)
                }
            }
        assertTrue(outcome.toString(), outcome is SetupOutcome.Saved)
        assertEquals(
            protocol,
            (outcome as SetupOutcome.Saved)
                .settings.providers
                .single()
                .profile.protocol,
        )
        assertEquals(listOf("/v1/models", trialPath), gateway.paths())
        assertEquals(closed.toSet(), sockets.closedWithARead())
        assertEquals(emptyList<String>(), sockets.onMain())
    }

    /** A server a form points at: its address, the paths it was asked for, and the main model it lists. */
    private class Gateway(
        val baseUrl: String,
        val paths: () -> List<String>,
        val model: String,
    )

    /** One socket operation: where it ran, and the source of the reply it closes, if any. */
    private class Operation(
        val name: String,
        val onMain: Boolean,
        val closing: String?,
        val frames: String,
    )

    /** Sockets that note each operation, with the frames that made it. */
    private class WatchedSockets : SocketFactory() {
        private val operations: MutableList<Operation> = CopyOnWriteArrayList()

        fun note(name: String) {
            val stack = Thread.currentThread().stackTrace
            val closing =
                stack
                    .firstOrNull { it.methodName == "close" && it.className.startsWith(HTTP1_SOURCES) }
                    ?.className
                    ?.removePrefix(HTTP1_SOURCES)
            val frames =
                stack
                    .filter { it.className.startsWith("dev.phoneagent") || it.className.startsWith("okhttp3") }
                    .filterNot { it.className.startsWith(MainThreadSocketsTest::class.java.name) }
                    .take(FRAMES)
                    .joinToString(" < ") { frame ->
                        "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
                    }
            operations += Operation(name, Looper.getMainLooper().isCurrentThread, closing, frames)
        }

        /** Every operation made on the main thread, with its frames. */
        fun onMain(): List<String> = operations.filter { it.onMain }.map { "${it.name} at ${it.frames}" }

        /** The sources ([TRIAL_END], [LISTING_REST]) of the replies whose closing read the socket. */
        fun closedWithARead(): Set<String> =
            operations.filter { it.name == "read" }.mapNotNullTo(mutableSetOf()) { it.closing }

        override fun createSocket(): Socket = WatchedSocket(this)

        override fun createSocket(
            host: String,
            port: Int,
        ): Socket = unused()

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = unused()

        override fun createSocket(
            host: InetAddress,
            port: Int,
        ): Socket = unused()

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = unused()

        private fun unused(): Nothing = throw UnsupportedOperationException("OkHttp opens its sockets unconnected")
    }

    private class WatchedSocket(
        private val sockets: WatchedSockets,
    ) : Socket() {
        private val input by lazy { WatchedInput(super.getInputStream(), sockets) }
        private val output by lazy { WatchedOutput(super.getOutputStream(), sockets) }

        override fun connect(
            endpoint: SocketAddress,
            timeout: Int,
        ) {
            sockets.note("connect")
            super.connect(endpoint, timeout)
        }

        override fun getInputStream(): InputStream = input

        override fun getOutputStream(): OutputStream = output
    }

    private class WatchedInput(
        stream: InputStream,
        private val sockets: WatchedSockets,
    ) : FilterInputStream(stream) {
        override fun read(): Int {
            sockets.note("read")
            return super.read()
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            sockets.note("read")
            return super.read(b, off, len)
        }
    }

    private class WatchedOutput(
        stream: OutputStream,
        private val sockets: WatchedSockets,
    ) : FilterOutputStream(stream) {
        override fun write(b: Int) {
            sockets.note("write")
            out.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            sockets.note("write")
            out.write(b, off, len)
        }
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"
        const val FRAMES = 14
        const val TEST_SECONDS = 60

        /** OkHttp's HTTP/1.1 response sources, named after this prefix. */
        const val HTTP1_SOURCES = "okhttp3.internal.http1.Http1ExchangeCodec$"

        /** A streamed reply (the trial's), whose end is read when it is closed early. */
        const val TRIAL_END = "ChunkedSource"

        /** A reply of known length (the listing), whose rest is read when it is closed early. */
        const val LISTING_REST = "FixedLengthSource"

        /** Past the 8 MiB the probe reads of a listing, so that closing it skips the rest. */
        const val OVERSIZED_LISTING_BYTES = 9 * 1024 * 1024
    }
}
