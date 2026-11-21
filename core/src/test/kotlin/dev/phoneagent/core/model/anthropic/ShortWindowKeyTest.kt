package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A listed window below the floor, with a key that is all digits: a listed window or a floor whose
 * decimal text holds the key is left out of the failure, in its text and its structured window alike.
 * The listing is masked before it is read, so a window written as the key never gets that far, and
 * one written as a string is not read at all; a number written another way (`1e5`) is still read.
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

    /** The run's result with [key], a listed window written as [listed] and a floor of [floor]. */
    private suspend fun failure(
        key: String,
        listed: Any,
        floor: Long,
    ): AnthropicProbeResult {
        val listing = """{"data":[{"id":"${Kit.MODEL.value}","max_input_tokens":$listed}],"has_more":false}"""
        val probe = Kit.adapters(CredentialResolver { _, _ -> SecretValue(key) }, client(listing)).probe()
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

    @Test
    fun `a listed window written another way that holds the key is left out`() =
        runTest {
            assertEquals(
                listOf(
                    AnthropicProbeResult.Failed(
                        AnthropicProbeStep.LIST_MODELS,
                        null,
                        "the listing gives ${Kit.MODEL} a context window below the smallest it is run with",
                        window = AnthropicWindowBelowFloor(Kit.MODEL, null, 150_000L),
                    ),
                    AnthropicProbeResult.Failed(
                        AnthropicProbeStep.LIST_MODELS,
                        null,
                        "the listing gives ${Kit.MODEL} a context window of 100000; it needs at least 150000",
                        window = AnthropicWindowBelowFloor(Kit.MODEL, 100_000, 150_000L),
                    ),
                ),
                listOf(failure("100000", "1e5", 150_000L), failure("77", "1e5", 150_000L)),
            )
            assertEquals(listOf("GET", "GET"), sent.map { it.method })
        }

    @Test
    fun `a listed window written as a string is not read`() =
        runTest {
            // The second holds the key once its escape is decoded: what masking the text cannot see.
            val results = listOf(failure("77", "\"1\"", 150_000L), failure("149999", "\"1${BS}u00349999\"", 150_000L))
            assertEquals(
                listOf(AnthropicProbeStep.TOOL_CALL to false, AnthropicProbeStep.TOOL_CALL to false),
                results.map { (it as? AnthropicProbeResult.Failed)?.step to ("149999" in it.toString()) },
            )
            assertEquals(listOf("GET", "POST", "GET", "POST"), sent.map { it.method })
        }
}

private const val BS = "\\"

private const val HTTP_OK = 200
