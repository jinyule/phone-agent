package dev.phoneagent.core.model.openai

import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.agent.text
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.send
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A ChatGPT plan error says none of the reply's words: not in its message, not in a "test and
 * save" result, not in the session log. Its kind and its diagnostic (status, body shape, code,
 * request id) are what it keeps of the reply.
 */
class PlanErrorWordsTest {
    @StartStop
    private val server = Kit.server()

    private fun profile() = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN)

    private fun model() =
        Kit.adapters(planBase = server.base()).unprobed(profile(), Kit.MODEL, Kit.capabilities(), Kit.blobs())

    private fun enqueueStream(body: String) {
        server.enqueue(
            MockResponse
                .Builder()
                .addHeader("Content-Type", "text/event-stream")
                .addHeader("x-request-id", "req_words_stream")
                .body(body)
                .build(),
        )
    }

    @Test
    fun `an error object's message stays out of a plan error`() =
        runTest {
            server.enqueueError(403, errorObject(), "x-request-id" to "req_words_http")
            val error = assertThrows<ModelError.PlanNotEligible> { model().send(Kit.request()) }
            assertFalse(WORDS in error.message.orEmpty(), error.message)
            assertEquals(
                ErrorDiagnostic(403, BodyShape.ERROR_OBJECT, "words_test_code", "req_words_http"),
                error.diagnostic,
            )
        }

    @Test
    fun `an admission detail stays out of a plan error`() =
        runTest {
            server.enqueueError(403, """{"detail":"$WORDS"}""", "x-request-id" to "req_words_http")
            val error = assertThrows<ModelError.PlanNotEligible> { model().send(Kit.request()) }
            assertFalse(WORDS in error.message.orEmpty(), error.message)
            assertEquals(ErrorDiagnostic(403, BodyShape.DETAIL, requestId = "req_words_http"), error.diagnostic)
        }

    @Test
    fun `a failed stream's message stays out of a plan error`() =
        runTest {
            enqueueStream(
                "data: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":" +
                    "{\"code\":\"words_test_code\",\"message\":\"$WORDS\"}}}\n\n",
            )
            val error = assertThrows<ModelError.Server> { model().send(Kit.request()) }
            assertFalse(WORDS in error.message.orEmpty(), error.message)
            assertEquals(
                ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, "words_test_code", "req_words_stream"),
                error.diagnostic,
            )
        }

    @Test
    fun `a whole JSON reply's error message stays out of a plan error`() =
        runTest {
            server.enqueue(
                MockResponse
                    .Builder()
                    .addHeader("Content-Type", "application/json")
                    .addHeader("x-request-id", "req_words_json")
                    .body(errorObject())
                    .build(),
            )
            val error = assertThrows<ModelError.Server> { model().send(Kit.request()) }
            assertFalse(WORDS in error.message.orEmpty(), error.message)
            assertEquals(
                ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, "words_test_code", "req_words_json"),
                error.diagnostic,
            )
        }

    @Test
    fun `test and save reports a plan failure without its words`() =
        runTest {
            server.enqueueError(403, """{"detail":"$WORDS"}""", "x-request-id" to "req_words_http")
            val probe = Kit.adapters(planBase = server.base()).probe()
            val failed = probe.testAndSave(profile(), Kit.MODEL, Kit.capabilities()) as ProbeResult.Failed
            assertFalse(WORDS in failed.message, failed.message)
            assertEquals(ErrorDiagnostic(403, BodyShape.DETAIL, requestId = "req_words_http"), failed.diagnostic)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the session log keeps a plan failure's diagnostic, not its words`() =
        runTest {
            server.enqueueError(403, """{"detail":"$WORDS"}""", "x-request-id" to "req_words_http")
            val error = assertThrows<ModelError.PlanNotEligible> { model().send(Kit.request()) }
            val harness = LoopHarness(this, FakeChatModel().fails(error))
            try {
                harness.start().followup(text("check the weather"))
                advanceUntilIdle()
                val attempt =
                    harness
                        .records()
                        .map { it.event }
                        .filterIsInstance<AssistantAttempt>()
                        .single()
                assertFalse(WORDS in attempt.message, attempt.message)
                assertEquals(ErrorDiagnostic(403, BodyShape.DETAIL, requestId = "req_words_http"), attempt.diagnostic)
            } finally {
                harness.loopScope.coroutineContext.job
                    .cancelAndJoin()
            }
        }

    @Test
    fun `a redirect's target stays out of a plan error`() =
        runTest {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(302)
                    .addHeader("Location", "https://elsewhere.example/$WORDS_PATH")
                    .build(),
            )
            val error = assertThrows<ModelError.InvalidRequest> { model().send(Kit.request()) }
            assertFalse(WORDS_PATH in error.message.orEmpty() || "elsewhere" in error.message.orEmpty(), error.message)
            assertEquals(ErrorDiagnostic(302, BodyShape.EMPTY), error.diagnostic)
        }

    @Test
    fun `a param that is not an identifier stays out of a plan error, one that is is kept`() =
        runTest {
            server.enqueueError(400, """{"error":{"message":"m","param":"$WORDS"}}""")
            val loose = assertThrows<ModelError.InvalidRequest> { model().send(Kit.request()) }
            assertEquals(null, loose.param)
            assertFalse(WORDS in loose.message.orEmpty(), loose.message)
            server.enqueueError(400, """{"error":{"message":"m","param":"tools"}}""")
            assertEquals("tools", assertThrows<ModelError.InvalidRequest> { model().send(Kit.request()) }.param)
        }

    private companion object {
        /** Words a reply wrote, which no mask recognizes. */
        const val WORDS = "the reply wrote these words"
        const val WORDS_PATH = "reply-wrote-this-path"

        fun errorObject(): String = """{"error":{"code":"words_test_code","message":"$WORDS"}}"""
    }
}
