package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * An error object with no message field, shown written back (model-layer §2): `Bearer` is matched
 * in each decoded string only, so a quote that ends a string, empty quotes in one, and the JSON
 * after them are no token, while a token in a string is masked there. The whole written back is
 * masked once more for the request's secrets only: a key written as a number in a stream's error
 * event, which is not masked before it is parsed, is still masked. The token is a made-up value of
 * no credential shape.
 */
class WrittenBackBearerTest {
    @StartStop
    private val server = Kit.server()

    /** The fields of an error object with no message field (name and string value), and how they are shown. */
    enum class WrittenBack(
        val fields: List<Pair<String, String>>,
        val shown: List<Pair<String, String>>,
    ) {
        /** Nothing after `Bearer ` in the string: the quote that ends it is no token's. */
        NOTHING_AFTER_THE_WORD(listOf("note" to "Bearer "), listOf("note" to "Bearer ")),
        NEXT_FIELD(
            listOf("a" to "Bearer ", "note" to "public diagnostic"),
            listOf("a" to "Bearer ", "note" to "public diagnostic"),
        ),
        NAME_ENDING_IN_THE_WORD(listOf("Bearer " to "v"), listOf("Bearer " to "v")),

        /** Empty quotes in the string are no token, written back or not. */
        EMPTY_QUOTES(listOf("note" to "Bearer \"\" then words"), listOf("note" to "Bearer \"\" then words")),

        /** A token in the string is masked there; the escape written back after it stays. */
        QUOTED_TOKEN(listOf("note" to "Bearer \"$TOKEN\" rejected"), listOf("note" to "Bearer ***\" rejected")),
        TOKEN_AND_NEXT_FIELD(
            listOf("a" to "Bearer $TOKEN", "note" to "public diagnostic"),
            listOf("a" to "Bearer ***", "note" to "public diagnostic"),
        ),
    }

    /**
     * The error of a call with [key] answered with an error object holding [fields], as a stream's
     * error chunk when [streamed].
     */
    private suspend fun failure(
        fields: String,
        key: String = Kit.FAKE_KEY,
        streamed: Boolean = false,
    ): ModelError {
        if (streamed) {
            server.enqueueSse(Kit.sse(errorObject(fields)))
        } else {
            server.enqueueError(500, errorObject(fields))
        }
        val model =
            Kit.adapters(Keys(key)).unprobed(Kit.profile(server.base()), Kit.MODEL, Kit.capabilities(), Kit.blobs())
        return assertThrows<ModelError> { model.send(Kit.request()) }
    }

    @ParameterizedTest
    @EnumSource(WrittenBack::class)
    fun `the JSON around a string that holds bearer is shown as it is`(case: WrittenBack) =
        runTest {
            val error = failure(json(case.fields))
            assertFalse(TOKEN in error.stackTraceToString(), "$case: the error shows the token")
            assertEquals("server error 500: " + errorObject(json(case.shown)), error.message, "$case")
        }

    @Test
    fun `the request's key written as a number is masked`() =
        runTest {
            val error = failure("\"code\":$NUMBER_KEY", key = NUMBER_KEY, streamed = true)
            assertFalse(NUMBER_KEY in error.stackTraceToString(), "the error shows the key")
            assertEquals("server error 500: " + errorObject("\"code\":***"), error.message)
        }

    private companion object {
        /** The token after `Bearer`, of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"

        /** A key of digits only, which a provider may write as a JSON number. */
        const val NUMBER_KEY = "73019428"

        /** [fields] as JSON object members, each name and value a string. */
        fun json(fields: List<Pair<String, String>>): String =
            fields.joinToString(",") { (name, value) -> "${JsonPrimitive(name)}:${JsonPrimitive(value)}" }

        /** An error object with no message field: [fields] after its type. */
        fun errorObject(fields: String): String = "{\"error\":{\"type\":\"x\",$fields}}"
    }
}
