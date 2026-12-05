package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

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

    private companion object {
        const val COMPLETED =
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}"
    }
}
