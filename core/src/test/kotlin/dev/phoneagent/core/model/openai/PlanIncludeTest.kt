package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * A ChatGPT plan error whose `param` is an index into `include` (`include[0]`): the plan error
 * keeps it as `include`, so "test and save" can still drop `include` and try again, and keeps no
 * other bracketed param. Either way the reply's own text stays out of the error.
 */
class PlanIncludeTest {
    @StartStop
    private val server = Kit.server()

    private fun profile() = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN)

    private fun model() =
        Kit.adapters(planBase = server.base()).unprobed(profile(), Kit.MODEL, Kit.capabilities(), Kit.blobs())

    private fun refusedParam(param: String) =
        server.enqueueError(400, """{"error":{"message":"$WORDS","param":"$param"}}""")

    @ParameterizedTest
    @ValueSource(strings = ["include[0]", "include[12]"])
    fun `test and save drops include for a plan when the trial call's error names an include index`(param: String) =
        runTest {
            server.enqueue(MockResponse.Builder().body("""{"models":[{"slug":"gpt-a","visibility":"list"}]}""").build())
            refusedParam(param)
            server.enqueueSse("data: $CONFIRMED\n\n")
            val probe = Kit.adapters(planBase = server.base()).probe()
            val result = probe.testAndSave(profile(), ModelId("gpt-a"), Kit.capabilities(), token = TOKEN)
            val passed =
                assertInstanceOf(ProbeResult.Passed::class.java, result, "requests=${server.requestCount}: $result")
            assertFalse(passed.wire.responses.includeEncryptedReasoning)
            assertEquals(3, server.requestCount)
        }

    @ParameterizedTest
    @ValueSource(strings = ["include[0]", "include[12]", "include[999999999]"])
    fun `a plan error keeps an include index as include, without the reply's words`(param: String) =
        runTest {
            refusedParam(param)
            val error = assertThrows<ModelError.InvalidRequest> { model().send(Kit.request()) }
            assertEquals("include", error.param)
            val message = error.message.orEmpty()
            assertFalse(WORDS in message || param in message, message)
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "include[foo]",
            "include[]",
            "include[-1]",
            "include[1234567890]",
            "include[0].text",
            "xinclude[0]",
        ],
    )
    fun `a plan error keeps no other bracketed param`(param: String) =
        runTest {
            refusedParam(param)
            val error = assertThrows<ModelError.InvalidRequest> { model().send(Kit.request()) }
            assertEquals(null, error.param)
            val message = error.message.orEmpty()
            assertFalse(WORDS in message || param in message, message)
        }

    private companion object {
        /** Words a reply wrote, which no mask recognizes. */
        const val WORDS = "the reply wrote these words"
        const val TOKEN = "pa-test-probe"
        const val CONFIRMED =
            """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call",""" +
                """"call_id":"call-include","namespace":"phoneagent","name":"confirm_connection",""" +
                """"arguments":"{\"token\":\"$TOKEN\"}"}]}}"""
    }
}
