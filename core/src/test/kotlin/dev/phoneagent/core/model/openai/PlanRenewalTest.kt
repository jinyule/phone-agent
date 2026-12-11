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
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException

/**
 * A ChatGPT plan's token around a refused request: what is sent, what the resolver hears and what
 * the error keeps, for the catalog and for inference alike.
 */
class PlanRenewalTest {
    @StartStop
    private val server = Kit.server()

    private fun profile() = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN)

    private fun adapters(credentials: CredentialResolver) = Kit.adapters(credentials, planBase = server.base())

    private fun model(credentials: CredentialResolver) =
        adapters(credentials).unprobed(profile(), Kit.MODEL, Kit.capabilities(), Kit.blobs())

    /** Hands out [first], then fails the renewal with [failure]; records what it is told is [refused]. */
    private class FailingRenewal(
        private val first: String,
        private val failure: () -> Throwable,
    ) : CredentialResolver {
        override suspend fun secret(
            credential: Credential,
            rejected: SecretValue?,
        ): SecretValue = if (rejected == null) SecretValue(first) else throw failure()

        val refused: MutableList<Pair<Credential, SecretValue>> = CopyOnWriteArrayList()

        override suspend fun refused(
            credential: Credential,
            value: SecretValue,
        ) {
            refused += credential to value
        }
    }

    /** A renewal failure that is not a [ModelError]. */
    private class RenewalBroke : RuntimeException("the renewal broke")

    private fun enqueueRefusedToken() {
        server.enqueueError(
            401,
            """{"error":{"code":"subscription_sharing_invalid_user"}}""",
            "x-request-id" to "req_first_401",
        )
    }

    @Test
    fun `a plan resolver that hands out nothing ends a catalog request before it is sent`() =
        runTest {
            // A reply waits, so an adapter that sends anyway gets an answer instead of hanging.
            server.enqueue(MockResponse.Builder().body("""{"models":[]}""").build())
            assertThrows<ModelError.SignInExpired> { adapters(Keys(null)).probe().listModels(profile()) }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `a plan resolver that hands out nothing ends an inference request before it is sent`() =
        runTest {
            server.enqueueSse(Kit.sse(COMPLETED))
            assertThrows<ModelError.SignInExpired> { model(Keys(null)).send(Kit.request()) }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `a renewal that fails keeps the refused catalog request's diagnostic`() =
        runTest {
            enqueueRefusedToken()
            val resolver = FailingRenewal("plan-token-a") { ModelError.SignInExpired() }
            val error = assertThrows<ModelError.SignInExpired> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(REFUSED_TOKEN, error.diagnostic)
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a renewal that fails keeps the refused inference request's diagnostic`() =
        runTest {
            enqueueRefusedToken()
            val resolver = FailingRenewal("plan-token-a") { ModelError.SignInExpired() }
            val error = assertThrows<ModelError.SignInExpired> { model(resolver).send(Kit.request()) }
            assertEquals(REFUSED_TOKEN, error.diagnostic)
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a renewal failure with a diagnostic of its own keeps it`() =
        runTest {
            enqueueRefusedToken()
            val own = ErrorDiagnostic(503, BodyShape.EMPTY)
            val resolver = FailingRenewal("plan-token-a") { ModelError.Overloaded(null).also { it.diagnostic = own } }
            val error = assertThrows<ModelError.Overloaded> { model(resolver).send(Kit.request()) }
            assertEquals(own, error.diagnostic)
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a renewal that throws something other than a model error ends a catalog request with it`() =
        runTest {
            enqueueRefusedToken()
            val resolver = FailingRenewal("plan-token-a") { RenewalBroke() }
            assertThrows<RenewalBroke> { adapters(resolver).probe().listModels(profile()) }
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a renewal that throws something other than a model error ends an inference request with it`() =
        runTest {
            enqueueRefusedToken()
            val resolver = FailingRenewal("plan-token-a") { RenewalBroke() }
            assertThrows<RenewalBroke> { model(resolver).send(Kit.request()) }
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a renewal cancelled during a catalog request passes the cancellation on`() =
        runTest {
            enqueueRefusedToken()
            val resolver = FailingRenewal("plan-token-a") { CancellationException("renewal cancelled") }
            val error = assertThrows<CancellationException> { adapters(resolver).probe().listModels(profile()) }
            assertEquals("renewal cancelled", error.message)
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `a renewal cancelled during an inference request passes the cancellation on`() =
        runTest {
            enqueueRefusedToken()
            val resolver = FailingRenewal("plan-token-a") { CancellationException("renewal cancelled") }
            val error = assertThrows<CancellationException> { model(resolver).send(Kit.request()) }
            assertEquals("renewal cancelled", error.message)
            assertEquals(1, server.requestCount)
            assertEquals(emptyList<Pair<Credential, SecretValue>>(), resolver.refused)
        }

    @Test
    fun `after a renewal, an inference error masks the new token in its words and its diagnostic`() =
        runTest {
            server.enqueueError(401, "{}")
            server.enqueueError(
                400,
                """{"error":{"message":"bad $RENEWED","code":"$RENEWED","param":"$RENEWED"}}""",
                "x-request-id" to RENEWED,
            )
            val renewing = model(Keys("plan-token-a", RENEWED))
            val error = assertThrows<ModelError.InvalidRequest> { renewing.send(Kit.request()) }
            assertFalse(RENEWED in error.message.orEmpty(), error.message)
            assertEquals(ErrorDiagnostic(400, BodyShape.ERROR_OBJECT), error.diagnostic)
        }

    @Test
    fun `after a renewal, a failed stream masks the new token in its words and its diagnostic`() =
        runTest {
            server.enqueueError(401, "{}")
            server.enqueue(
                MockResponse
                    .Builder()
                    .addHeader("Content-Type", "text/event-stream")
                    .addHeader("x-request-id", RENEWED)
                    .body(
                        "data: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":" +
                            "{\"code\":\"$RENEWED\",\"message\":\"bad $RENEWED\"}}}\n\n",
                    ).build(),
            )
            val error = assertThrows<ModelError.Server> { model(Keys("plan-token-a", RENEWED)).send(Kit.request()) }
            assertFalse(RENEWED in error.message.orEmpty(), error.message)
            assertEquals(ErrorDiagnostic(null, BodyShape.ERROR_OBJECT), error.diagnostic)
        }

    private companion object {
        /** A renewed token that does not start with the first one, so masking the first cannot hide it. */
        const val RENEWED = "renewed7value"

        const val COMPLETED =
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}"

        val REFUSED_TOKEN =
            ErrorDiagnostic(401, BodyShape.ERROR_OBJECT, "subscription_sharing_invalid_user", "req_first_401")
    }
}
