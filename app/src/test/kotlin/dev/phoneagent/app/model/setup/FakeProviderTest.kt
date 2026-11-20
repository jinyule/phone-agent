package dev.phoneagent.app.model.setup

import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.URI

/**
 * [FakeProvider] is dialled at the address it listens on: its URL holds that address, not a host
 * name that also resolves to IPv6 loopback, where another test's server may listen on the same
 * port number.
 */
class FakeProviderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()

    @After
    fun stop() {
        provider.close()
    }

    @Test
    fun theUrlHoldsTheLoopbackAddressTheServerListensOn() {
        assertEquals("127.0.0.1", URI(provider.baseUrl).host)
    }

    @Test
    fun aServerOnIpv6LoopbackAtTheSamePortGetsNoRequest() {
        val port = URI(provider.baseUrl).port
        MockWebServer().use { other ->
            val closing = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            other.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = closing
                }
            val unavailable =
                try {
                    other.start(InetAddress.getByName(IPV6_LOOPBACK), port)
                    null
                } catch (notHere: IOException) {
                    // No IPv6 loopback on this machine, or the port is taken there: nothing to compare.
                    notHere
                }
            assumeTrue("cannot listen on [$IPV6_LOOPBACK]:$port: $unavailable", unavailable == null)
            val services = ModelServices(temp.newFolder("files"), temp.newFolder("no_backup"), SoftwareCipher())
            val form =
                ProviderForm
                    .start(null)
                    .copy(baseUrl = provider.baseUrl, auth = AuthChoice.NONE, mainModel = "main-model")
            val outcome = runBlocking { services.testAndSave(form) }
            assertEquals("$outcome", listOf(true, 0), listOf(outcome is SetupOutcome.Saved, other.requestCount))
        }
    }
}

private const val IPV6_LOOPBACK = "::1"
