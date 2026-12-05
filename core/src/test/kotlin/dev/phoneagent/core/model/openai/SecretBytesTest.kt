package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.openai.Kit.assertBearer
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.next
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The bytes of a secret between the resolver and the wire (`CredentialResolver.secret`): a ChatGPT
 * plan's token goes out and comes back after a 401 exactly as the resolver handed it out, or not
 * at all; an API key is still sent without surrounding whitespace.
 */
class SecretBytesTest {
    @StartStop
    private val server = Kit.server()

    private fun adapters(keys: Keys) = Kit.adapters(keys, planBase = server.base())

    private fun profile(credential: Credential = Kit.PLAN) =
        Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = credential)

    @Test
    fun `a plan token goes out unchanged and a 401 hands back the same bytes`() =
        runTest {
            val token = "!plan.token-_~"
            server.enqueueError(401, "{}")
            server.enqueue(MockResponse.Builder().body("""{"models":[]}""").build())
            val keys = Keys(token, "plan-token-new")
            adapters(keys).probe().listModels(profile())
            server.next().assertBearer(token)
            server.next().assertBearer("plan-token-new")
            assertEquals(listOf(Kit.PLAN to null, Kit.PLAN to SecretValue(token)), keys.asked)
        }

    @Test
    fun `a plan token that would need changing is refused, not trimmed, and nothing is sent`() =
        runTest {
            val refused =
                listOf(
                    "",
                    " plan-token",
                    "plan-token ",
                    "plan token",
                    "plan-token" + Char(9),
                    "plan-token" + Char(10),
                    "plan-token" + Char(0x7F),
                    "plan-t" + Char(0xF6) + "ken",
                )
            for (token in refused) {
                // Each call has its reply waiting: an adapter that sends anyway gets an answer and
                // returns, so the assertions below see it instead of a test that never ends.
                server.enqueue(MockResponse.Builder().body("""{"models":[]}""").build())
                assertThrows<ModelError.SignInExpired>("listing, ${token.length}") {
                    adapters(Keys(token)).probe().listModels(profile())
                }
                server.enqueueSse(COMPLETED)
                val model = adapters(Keys(token)).unprobed(profile(), Kit.MODEL, Kit.capabilities(), Kit.blobs())
                assertThrows<ModelError.SignInExpired>("inference, ${token.length}") {
                    model.send(Kit.request())
                }
                server.enqueue(MockResponse.Builder().body("""{"models":[{"slug":"m","visibility":"list"}]}""").build())
                val trial = adapters(Keys(token)).probe().testAndSave(profile(), Kit.MODEL, Kit.capabilities())
                assertEquals(
                    ProbeResult.Failed(ProbeStep.LIST_MODELS, ModelError.SignInExpired().kind, "sign-in expired"),
                    trial,
                    "test and save, ${token.length}",
                )
            }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `an API key is sent without surrounding whitespace, and a blank one not at all`() =
        runTest {
            server.enqueue(MockResponse.Builder().body("""{"data":[]}""").build())
            adapters(Keys("  sk-test-padded" + Char(9))).probe().listModels(profile(Kit.KEY))
            server.next().assertBearer("sk-test-padded")

            server.enqueue(MockResponse.Builder().body("""{"data":[]}""").build())
            adapters(Keys("   ")).probe().listModels(profile(Kit.KEY))
            assertNull(server.next().headers["Authorization"])
        }

    private companion object {
        val COMPLETED =
            Kit.sse("{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}")
    }
}
