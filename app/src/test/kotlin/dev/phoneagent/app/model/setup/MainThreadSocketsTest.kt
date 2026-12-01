package dev.phoneagent.app.model.setup

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.testing.openAiAdaptersOn
import kotlinx.coroutines.runBlocking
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

/**
 * "Test and save" started on the main thread, as the settings screen starts it, does no socket I/O
 * there: Android refuses network on the main thread (NetworkOnMainThreadException), which the JVM
 * does not, so the client's sockets record every connect, read and write made on the main thread.
 * The trial's reply ends in a chunk sent apart, as a gateway may send it: the client reads it when
 * the reply is closed.
 */
@RunWith(AndroidJUnit4::class)
class MainThreadSocketsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()
    private val sockets = WatchedSockets()
    private val services by lazy {
        ModelServices(temp.newFolder("files"), temp.newFolder("no_backup"), SoftwareCipher(), probeWith = {
            openAiAdaptersOn(sockets, it).probe()
        })
    }

    @After
    fun stop() {
        provider.close()
    }

    @Test
    fun chatCompletionsDoNoSocketIoOnTheMainThread() {
        testAndSaveOnTheMainThread(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions")
    }

    @Test
    fun responsesDoNoSocketIoOnTheMainThread() {
        testAndSaveOnTheMainThread(ModelProtocol.OPENAI_RESPONSES, "/v1/responses")
    }

    private fun testAndSaveOnTheMainThread(
        protocol: ModelProtocol,
        trialPath: String,
    ) {
        check(Looper.getMainLooper().isCurrentThread) { "not on the main thread" }
        provider.trialEndDelayMillis = END_DELAY_MILLIS
        val form =
            ProviderForm
                .start(null)
                .copy(baseUrl = provider.baseUrl, apiKey = KEY, mainModel = "main-model", protocol = protocol)
        val outcome =
            runBlocking {
                services.reload()
                services.testAndSave(form)
            }
        assertTrue(outcome.toString(), outcome is SetupOutcome.Saved)
        assertEquals(
            protocol,
            (outcome as SetupOutcome.Saved)
                .settings.providers
                .single()
                .profile.protocol,
        )
        assertEquals(listOf("/v1/models", trialPath), provider.requests.map { it.path })
        assertTrue("no socket was used", sockets.used.isNotEmpty())
        assertEquals(emptyList<String>(), sockets.onMain)
    }

    /** Sockets that note each operation made on the main thread, with the frames that made it. */
    private class WatchedSockets : SocketFactory() {
        val onMain: MutableList<String> = CopyOnWriteArrayList()
        val used: MutableList<String> = CopyOnWriteArrayList()

        fun note(operation: String) {
            used += operation
            if (Looper.getMainLooper().isCurrentThread) {
                val frames =
                    Thread
                        .currentThread()
                        .stackTrace
                        .filter { it.className.startsWith("dev.phoneagent") || it.className.startsWith("okhttp3") }
                        .filterNot { it.className.startsWith(MainThreadSocketsTest::class.java.name) }
                        .take(FRAMES)
                        .joinToString(" < ") { frame ->
                            "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
                        }
                onMain += "$operation at $frames"
            }
        }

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

        /** Longer than OkHttp waits for the rest of a reply it closes early (100 ms). */
        const val END_DELAY_MILLIS = 300L
    }
}
