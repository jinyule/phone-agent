package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.openai.Kit.assertBearer
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.next
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import okhttp3.Headers.Companion.headersOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * A ChatGPT plan failure is classified by its exact `error.code` (Sign in with ChatGPT, "Errors and
 * recovery"), and whether it is worth one fresh token follows that same classification: its
 * `type`, a code's prefix and other providers' numeric codes take no part. API key errors keep
 * reading them.
 */
class PlanErrorCodeTest {
    @StartStop
    private val server = Kit.server()

    private fun profile() = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN)

    private fun http(
        status: Int,
        body: String,
        plan: Boolean = true,
    ): ModelError {
        val failure = HttpFailure(status, headersOf(), body)
        return if (plan) {
            PlanErrors.fromHttp(failure, Kit.NOW_MS, Redactor.SHAPES_ONLY).error
        } else {
            ProviderErrors.fromHttp(failure, Kit.NOW_MS, Redactor.SHAPES_ONLY)
        }
    }

    private fun stream(
        code: String?,
        type: String?,
    ): ModelError = ProviderErrors.fromStream(ProviderError("m", code, type, null), plan = true)

    /** A 401 with [body], then a catalog: the models the listing returns, with what was sent checked. */
    private suspend fun listedAfterRefused(body: String): List<ModelId>? {
        server.enqueueError(401, body)
        server.enqueue(MockResponse.Builder().body("""{"models":[{"slug":"gpt-a","visibility":"list"}]}""").build())
        val keys = Keys("plan-token-old", "plan-token-new")
        val listed =
            Kit
                .adapters(keys, planBase = server.base())
                .probe()
                .listModels(profile())
                ?.map { it.id }
        assertEquals(listOf(Kit.PLAN to null, Kit.PLAN to SecretValue("plan-token-old")), keys.asked)
        server.next().assertBearer("plan-token-old")
        server.next().assertBearer("plan-token-new")
        return listed
    }

    @Test
    fun `a 401 with a known code is classified by the code, not by a quota type`() {
        val body = """{"error":{"code":"subscription_sharing_invalid_user","type":"insufficient_quota"}}"""
        val error = http(401, body)
        assertEquals(ModelErrorKind.AUTH, error.kind)
        assertEquals("subscription_sharing_invalid_user", error.diagnostic?.code)
        assertFalse("insufficient_quota" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `a 401 with a known code and a quota type gets one fresh token`() =
        runTest {
            val body = """{"error":{"code":"subscription_sharing_invalid_user","type":"insufficient_quota"}}"""
            assertEquals(listOf(ModelId("gpt-a")), listedAfterRefused(body))
        }

    @Test
    fun `a 401 with an unknown code and a grant type is classified by its status`() {
        val body = """{"error":{"code":"words_unknown_code","type":"chatpass_v2_invalid_authorization_context"}}"""
        val error = http(401, body)
        assertEquals(ModelErrorKind.AUTH, error.kind)
        assertEquals("words_unknown_code", error.diagnostic?.code)
    }

    @Test
    fun `a 401 with an unknown code and a grant type gets one fresh token`() =
        runTest {
            val body = """{"error":{"code":"words_unknown_code","type":"chatpass_v2_invalid_authorization_context"}}"""
            assertEquals(listOf(ModelId("gpt-a")), listedAfterRefused(body))
        }

    @Test
    fun `a 401 whose type alone names a grant error gets one fresh token`() =
        runTest {
            val body = """{"error":{"type":"chatpass_v2_scope_not_authorized"}}"""
            assertEquals(listOf(ModelId("gpt-a")), listedAfterRefused(body))
        }

    @Test
    fun `a 403 whose type alone says quota is a plan refusal`() {
        assertEquals(ModelErrorKind.PLAN_NOT_ELIGIBLE, http(403, """{"error":{"type":"insufficient_quota"}}""").kind)
    }

    @Test
    fun `another provider's numeric quota code means nothing to a plan`() {
        assertEquals(ModelErrorKind.PLAN_NOT_ELIGIBLE, http(403, """{"error":{"code":"1113"}}""").kind)
    }

    @Test
    fun `another provider's numeric rate limit code means nothing to a plan`() {
        assertEquals(ModelErrorKind.INVALID_REQUEST, http(400, """{"error":{"code":"1302"}}""").kind)
    }

    @Test
    fun `a code that only starts like another provider's rate limit code means nothing to a plan`() {
        assertEquals(ModelErrorKind.INVALID_REQUEST, http(400, """{"error":{"code":"Throttling.RateQuota"}}""").kind)
    }

    @Test
    fun `a stream error's type alone does not classify a plan failure`() {
        assertEquals(ModelErrorKind.SERVER, stream(code = null, type = "insufficient_quota").kind)
    }

    @Test
    fun `another provider's numeric code inside a plan stream means nothing`() {
        assertEquals(ModelErrorKind.SERVER, stream(code = "1113", type = null).kind)
    }

    @Test
    fun `an API key error still reads the type, numeric codes and prefixes`() {
        val type = http(403, """{"error":{"type":"insufficient_quota"}}""", plan = false)
        val numeric = http(403, """{"error":{"code":"1113"}}""", plan = false)
        val prefix = http(400, """{"error":{"code":"Throttling.RateQuota"}}""", plan = false)
        assertEquals(
            listOf(ModelErrorKind.QUOTA_EXCEEDED, ModelErrorKind.QUOTA_EXCEEDED, ModelErrorKind.RATE_LIMITED),
            listOf(type.kind, numeric.kind, prefix.kind),
        )
    }
}
