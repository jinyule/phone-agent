package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.CredentialKind
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.kind
import okhttp3.Headers
import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Where a ChatGPT plan sign-in may send its token (model-layer §3.2, §4.2): `GET {base}/models` and
 * `POST {base}/responses`, nothing else. Production is OpenAI's API ([PRODUCTION_PLAN_ROUTE]);
 * only tests build another one. A profile's base URL decides nothing for the plan: it must name
 * [base] exactly (scheme, host, port and path), else the request fails before any secret is
 * fetched.
 */
internal class PlanRoute(
    val base: HttpUrl,
) {
    /** The model catalog. */
    val models: HttpUrl = base.newBuilder().addPathSegment("models").build()

    /** The Responses endpoint. */
    val responses: HttpUrl = base.newBuilder().addPathSegment("responses").build()

    /**
     * The extra headers of a catalog request: none, whatever the profile holds. The Responses
     * request has none either: [WireRules.accept] refuses a plan wire that carries any.
     */
    val headers: Headers = headersOf()

    /**
     * Whether [profile] signs in with a ChatGPT plan, checked: throws [ModelError.InvalidRequest] when it
     * does and names another base URL than [base]. Call it before fetching the secret.
     */
    fun checkedPlan(profile: ProviderProfile): Boolean {
        if (profile.credential.kind != CredentialKind.CHATGPT_PLAN) return false
        if (profile.baseUrl.toHttpUrlOrNull() != base) {
            throw ModelError.InvalidRequest("baseUrl", "ChatGPT plan sign-in only sends its token to $base")
        }
        return true
    }
}

/** OpenAI's API, the only route a ChatGPT plan's token goes to outside tests. */
internal val PRODUCTION_PLAN_ROUTE: PlanRoute = PlanRoute(ProviderPresets.CHATGPT.baseUrl.toHttpUrl())
