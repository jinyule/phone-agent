package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.next
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A ChatGPT plan token refused for good ([CredentialResolver.refused]): a 401 a fresh token was
 * meant to fix that came back after the fresh token, or a renewal that gave back no token the
 * request can send (nothing, the refused value, or a value that would have to be changed). The
 * resolver hears of it once, with the last value sent, and the next request does not send it;
 * nothing else tells it so.
 */
class PlanRefusedTest {
    @StartStop
    private val server = Kit.server()

    private fun profile() = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN)

    private fun adapters(credentials: CredentialResolver) = Kit.adapters(credentials, planBase = server.base())

    private fun model(credentials: CredentialResolver) =
        adapters(credentials).unprobed(profile(), Kit.MODEL, Kit.capabilities(), Kit.blobs())

    /**
     * A sign-in that renews to the next of [values] when the current one comes back as rejected
     * (`null` renews to nothing), and before handing out a value it was told was refused.
     */
    private class Renewing(
        private vararg val values: String?,
    ) : CredentialResolver {
        private var at = 0
        private var refusedCurrent = false
        val refused: MutableList<Pair<Credential, SecretValue>> = CopyOnWriteArrayList()

        override suspend fun secret(
            credential: Credential,
            rejected: SecretValue?,
        ): SecretValue? {
            val renews = refusedCurrent || (rejected != null && rejected.value == values[at])
            if (renews) at = minOf(at + 1, values.size - 1)
            refusedCurrent = false
            return values[at]?.let(::SecretValue)
        }

        override suspend fun refused(
            credential: Credential,
            value: SecretValue,
        ) {
            refused += credential to value
            if (value.value == values[at]) refusedCurrent = true
        }
    }

    private fun refusedToken() =
        server.enqueueError(
            401,
            """{"error":{"code":"subscription_sharing_invalid_user"}}""",
            "x-request-id" to "req_refused",
        )

    private fun listing() = server.enqueue(MockResponse.Builder().body("""{"models":[]}""").build())

    private fun completed() = server.enqueueSse(Kit.wire("openai-responses/text.sse"))

    private fun bearers(count: Int) = List(count) { server.next().headers["Authorization"] }

    @Test
    fun `a catalog token refused after its renewal is reported once and not sent again`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b", "plan-c")
            refusedToken()
            refusedToken()
            assertThrows<ModelError.Auth> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-b")), resolver.refused)
            listing()
            adapters(resolver).probe().listModels(profile())
            assertEquals(listOf("Bearer plan-a", "Bearer plan-b", "Bearer plan-c"), bearers(3))
            assertEquals(1, resolver.refused.size)
        }

    @Test
    fun `an inference token refused after its renewal is reported once and not sent again`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b", "plan-c")
            refusedToken()
            refusedToken()
            assertThrows<ModelError.Auth> { model(resolver).send(Kit.request()) }
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-b")), resolver.refused)
            completed()
            model(resolver).send(Kit.request())
            assertEquals(listOf("Bearer plan-a", "Bearer plan-b", "Bearer plan-c"), bearers(3))
            assertEquals(1, resolver.refused.size)
        }

    @Test
    fun `a catalog renewal that hands back the refused token sends nothing more`() =
        runTest {
            val resolver = Renewing("plan-a")
            refusedToken()
            listing()
            val error = assertThrows<ModelError.SignInExpired> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-a")), resolver.refused)
            assertEquals(REFUSED, error.diagnostic)
        }

    @Test
    fun `an inference renewal that hands back the refused token sends nothing more`() =
        runTest {
            val resolver = Renewing("plan-a")
            refusedToken()
            completed()
            val error = assertThrows<ModelError.SignInExpired> { model(resolver).send(Kit.request()) }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-a")), resolver.refused)
            assertEquals(REFUSED, error.diagnostic)
        }

    @Test
    fun `a catalog renewal that hands out nothing sends nothing more`() =
        runTest {
            val resolver = Renewing("plan-a", null)
            refusedToken()
            listing()
            val error = assertThrows<ModelError.SignInExpired> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-a")), resolver.refused)
            assertEquals(REFUSED, error.diagnostic)
        }

    @Test
    fun `an inference renewal that hands out nothing sends nothing more`() =
        runTest {
            val resolver = Renewing("plan-a", null)
            refusedToken()
            completed()
            val error = assertThrows<ModelError.SignInExpired> { model(resolver).send(Kit.request()) }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-a")), resolver.refused)
            assertEquals(REFUSED, error.diagnostic)
        }

    // Renewed tokens a plan request cannot send as handed out: empty, a space, a control character, not ASCII,
    // and a token with blanks around it, which is not trimmed to make it sendable.
    @ParameterizedTest
    @ValueSource(strings = ["", "plan b", "plan\tb", "plan-\u00e9", " plan-b ", "plan-b\t"])
    fun `a catalog renewal that hands out a token it cannot send sends nothing more`(renewed: String) =
        runTest {
            val resolver = Renewing("plan-a", renewed)
            refusedToken()
            listing()
            val error = assertThrows<ModelError.SignInExpired> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-a")), resolver.refused)
            assertEquals(REFUSED, error.diagnostic)
        }

    @ParameterizedTest
    @ValueSource(strings = ["", "plan b", "plan\tb", "plan-\u00e9", " plan-b ", "plan-b\t"])
    fun `an inference renewal that hands out a token it cannot send sends nothing more`(renewed: String) =
        runTest {
            val resolver = Renewing("plan-a", renewed)
            refusedToken()
            completed()
            val error = assertThrows<ModelError.SignInExpired> { model(resolver).send(Kit.request()) }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(Kit.PLAN to SecretValue("plan-a")), resolver.refused)
            assertEquals(REFUSED, error.diagnostic)
        }

    @Test
    fun `a 401 the fresh token fixes reports nothing`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b", "plan-c")
            refusedToken()
            listing()
            adapters(resolver).probe().listModels(profile())
            refusedToken()
            completed()
            model(resolver).send(Kit.request())
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a grant the request is not authorized for reports nothing`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b")
            server.enqueueError(401, """{"error":{"code":"chatpass_v2_scope_not_authorized"}}""")
            assertThrows<ModelError.Auth> { adapters(resolver).probe().listModels(profile()) }
            refusedToken()
            server.enqueueError(401, """{"error":{"code":"chatpass_v2_invalid_authorization_context"}}""")
            assertThrows<ModelError.Auth> { model(resolver).send(Kit.request()) }
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a server failure after the renewal reports nothing`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b", "plan-c")
            refusedToken()
            server.enqueueError(500, "{}")
            assertThrows<ModelError.Server> { adapters(resolver).probe().listModels(profile()) }
            refusedToken()
            server.enqueueError(503, "{}")
            assertThrows<ModelError.Overloaded> { model(resolver).send(Kit.request()) }
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a rate limit after the renewal reports nothing`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b")
            refusedToken()
            server.enqueueError(429, "{}")
            assertThrows<ModelError.RateLimited> { model(resolver).send(Kit.request()) }
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a network failure after the renewal reports nothing`() =
        runTest {
            val resolver = Renewing("plan-a", "plan-b")
            refusedToken()
            server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
            assertThrows<ModelError.Network> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `an API key's 401 reports nothing`() =
        runTest {
            val resolver = Renewing("key-a", "key-b")
            server.enqueueError(401, "{}")
            val key = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.KEY)
            assertThrows<ModelError.Auth> { adapters(resolver).probe().listModels(key) }
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    private companion object {
        val REFUSED = ErrorDiagnostic(401, BodyShape.ERROR_OBJECT, "subscription_sharing_invalid_user", "req_refused")
    }
}
