package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.CredentialResolver
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A listed window below the floor, with a key that is all digits: a floor whose decimal text holds the
 * key is left out of the failure, in its text and its structured window alike. A listed window that
 * holds it never gets that far: the listing is masked before it is read, so the run goes on to the
 * trial without the window.
 */
class ShortWindowKeyTest {
    private val sent = mutableListOf<Request>()

    /** A client that answers every request with [listing] itself, with no socket. */
    private fun client(listing: String): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                sent += request
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(HTTP_OK)
                    .message("OK")
                    .body(listing.toResponseBody())
                    .build()
            }.build()

    /** The run's result with [key], a listed window of [listed] and a floor of [floor]. */
    private suspend fun failure(
        key: String,
        listed: Int,
        floor: Long,
    ): AnthropicProbeResult {
        val listing = """{"data":[{"id":"${Kit.MODEL.value}","max_input_tokens":$listed}],"has_more":false}"""
        val probe = Kit.adapters(CredentialResolver { _, _ -> key }, client(listing)).probe()
        return probe.testAndSave(Kit.profile(), Kit.MODEL, Kit.CAPABILITIES, token = "pa-1234", contextFloor = floor)
    }

    @Test
    fun `a floor that holds the key is left out`() =
        runTest {
            val hidden = "the listing gives ${Kit.MODEL} a context window below the smallest it is run with"
            assertEquals(
                listOf(
                    AnthropicProbeResult.Failed(
                        AnthropicProbeStep.LIST_MODELS,
                        null,
                        hidden,
                        window = AnthropicWindowBelowFloor(Kit.MODEL, 1, null),
                    ),
                    AnthropicProbeResult.Failed(
                        AnthropicProbeStep.LIST_MODELS,
                        null,
                        hidden,
                        window = AnthropicWindowBelowFloor(Kit.MODEL, 1, null),
                    ),
                    AnthropicProbeResult.Failed(
                        AnthropicProbeStep.LIST_MODELS,
                        null,
                        "the listing gives ${Kit.MODEL} a context window of 1; it needs at least 150000",
                        window = AnthropicWindowBelowFloor(Kit.MODEL, 1, 150_000L),
                    ),
                ),
                listOf(failure("150000", 1, 150_000L), failure("5000", 1, 150_000L), failure("77", 1, 150_000L)),
            )
            assertEquals(listOf("GET", "GET", "GET"), sent.map { it.method })
        }

    @Test
    fun `a listed window that holds the key is not read`() =
        runTest {
            val result = failure("149999", 149_999, 150_000L)
            assertEquals(
                listOf(AnthropicProbeStep.TOOL_CALL, false),
                listOf((result as? AnthropicProbeResult.Failed)?.step, "149999" in result.toString()),
            )
            assertEquals(listOf("GET", "POST"), sent.map { it.method })
        }
}

private const val HTTP_OK = 200
