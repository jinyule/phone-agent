package dev.phoneagent.core.model.openai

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
 * A listed window below the floor, with a key that is all digits: a number whose decimal text holds
 * the key is left out of the failure, in its text and its structured window alike.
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
    ): ProbeResult {
        val listing = """{"data":[{"id":"${Kit.MODEL.value}","context_length":$listed}]}"""
        val probe = Kit.adapters(CredentialResolver { _, _ -> SecretValue(key) }, client(listing)).probe()
        return probe.testAndSave(
            Kit.profile("https://sample.invalid/v1"),
            Kit.MODEL,
            Kit.capabilities(),
            token = "pa-1234",
            contextFloor = floor,
        )
    }

    @Test
    fun `a listed window or a floor that holds the key is left out`() =
        runTest {
            val hidden = "the listing gives test-model a context window below the smallest it is run with"
            assertEquals(
                listOf(
                    ProbeResult.Failed(
                        ProbeStep.LIST_MODELS,
                        null,
                        hidden,
                        window = WindowBelowFloor(Kit.MODEL, null, 150_000L),
                    ),
                    ProbeResult.Failed(
                        ProbeStep.LIST_MODELS,
                        null,
                        hidden,
                        window = WindowBelowFloor(Kit.MODEL, null, 150_000L),
                    ),
                    ProbeResult.Failed(
                        ProbeStep.LIST_MODELS,
                        null,
                        hidden,
                        window = WindowBelowFloor(Kit.MODEL, 1, null),
                    ),
                    ProbeResult.Failed(
                        ProbeStep.LIST_MODELS,
                        null,
                        "the listing gives test-model a context window of 149999; it needs at least 150000",
                        window = WindowBelowFloor(Kit.MODEL, 149_999, 150_000L),
                    ),
                ),
                listOf(
                    failure("149999", 149_999, 150_000L),
                    failure("4999", 149_999, 150_000L),
                    failure("150000", 1, 150_000L),
                    failure("77", 149_999, 150_000L),
                ),
            )
            assertEquals(listOf("GET", "GET", "GET", "GET"), sent.map { it.method })
        }
}

private const val HTTP_OK = 200
