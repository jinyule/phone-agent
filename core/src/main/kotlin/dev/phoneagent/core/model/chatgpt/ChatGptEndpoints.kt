package dev.phoneagent.core.model.chatgpt

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Where sign-in talks to (token sharing docs, "Registration and sign-in" and "Accounts and
 * sessions"; discovery and JWKS fetched and compared 2026-11-21). The authorization, token and
 * JWKS URLs and the issuer are fixed; the revocation URL is read from discovery and must be on
 * the issuer's origin. [OPENAI] is the only value outside tests: tests point [issuer] at
 * a local server.
 *
 * @property issuer the `iss` an ID token must carry, exactly, and the origin of every OAuth request.
 */
public class ChatGptEndpoints internal constructor(
    internal val issuer: String,
) {
    /** The issuer's scheme, host and port: the only place OAuth requests go. */
    internal val origin: HttpUrl = issuer.toHttpUrl()

    init {
        val bare =
            origin
                .newBuilder()
                .username("")
                .password("")
                .encodedPath("/")
                .query(null)
                .fragment(null)
                .build()
        require(issuer == bare.toString().removeSuffix("/")) { "issuer must be an origin, written as one" }
    }

    /** Where the browser is sent to authorize. */
    internal val authorize: HttpUrl = at(AUTHORIZE_PATH)

    /** Code exchange and refresh. */
    internal val token: HttpUrl = at(TOKEN_PATH)

    /** The issuer's signing keys. */
    internal val jwks: HttpUrl = at(JWKS_PATH)

    /** OpenID discovery: read for the revocation URL only. */
    internal val discovery: HttpUrl = at(DISCOVERY_PATH)

    private fun at(path: String): HttpUrl = origin.newBuilder().encodedPath(path).build()

    /** The production endpoints and the fixed values of the flow. */
    public companion object {
        /** OpenAI's sign-in service. */
        public val OPENAI: ChatGptEndpoints = ChatGptEndpoints("https://auth.openai.com")

        /** `resource` of authorization, exchange and refresh: the API the access token is for. */
        public const val RESOURCE: String = "https://api.openai.com/v1"

        /** The scope that allows ChatGPT plan use; without it the sign-in holds but sends no requests. */
        public const val PLAN_SCOPE: String = "chatgpt.tokens.use.direct"

        /** Every scope an authorization asks for: identity, then plan use. */
        public const val SCOPES: String = "openid profile email offline_access resource.invoke $PLAN_SCOPE"

        /** `agent_name_hint` of a first registration: the app's name, the same on every install. */
        public const val AGENT_NAME: String = "PhoneAgent"

        /** Where the user reviews and limits this app's use of their plan. */
        public const val USAGE_PAGE: String = "https://chatgpt.com/settings/usage"

        /** `client_id` of a first registration; never an issued id ([ClientId]). */
        internal const val DYNAMIC_CLIENT: String = "dynamic_agent_client"

        /** The loopback callback's path; only the port may change between attempts. */
        internal const val CALLBACK_PATH: String = "/auth/callback"

        private const val AUTHORIZE_PATH = "/api/accounts/authorize"
        private const val TOKEN_PATH = "/api/accounts/oauth/token"
        private const val JWKS_PATH = "/.well-known/jwks.json"
        private const val DISCOVERY_PATH = "/.well-known/openid-configuration"
    }
}
