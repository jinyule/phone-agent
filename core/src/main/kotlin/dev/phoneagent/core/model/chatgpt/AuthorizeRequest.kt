package dev.phoneagent.core.model.chatgpt

/**
 * A client id OpenAI issued for one registration (registration and sign-in, step 3): visible
 * characters of the URL-safe set, at most [MAX_LENGTH]. Never [ChatGptEndpoints.DYNAMIC_CLIENT],
 * which only starts a registration. Not secret. Saved ones load through [parse] (a file is a
 * boundary), and so do ones a callback brings.
 */
@JvmInline
public value class ClientId private constructor(
    /** The id as issued. */
    public val value: String,
) {
    override fun toString(): String = value

    /** Reading client ids. */
    public companion object {
        /** The longest client id [parse] accepts. */
        public const val MAX_LENGTH: Int = 255

        /** [text] as an issued client id, or `null` when it cannot be one. */
        public fun parse(text: String): ClientId? =
            if (text.length <= MAX_LENGTH && CLIENT_ID.matches(text) && text != ChatGptEndpoints.DYNAMIC_CLIENT) {
                ClientId(text)
            } else {
                null
            }
    }
}

private val CLIENT_ID = Regex("[A-Za-z0-9._~-]+")

/**
 * What one authorization attempt asks the authorization endpoint for (registration and sign-in,
 * step 2). [NewRegistration] registers a client; [Returning] signs in again with an issued one.
 */
internal sealed interface Authorization {
    /** First sign-in of an account: `dynamic_agent_client` with the app's name. */
    data object NewRegistration : Authorization

    /**
     * Sign-in again with [clientId]. [idTokenHint] only while the registration still holds the ID
     * token of its last sign-in; [loginHint] only a verified, non-empty email. [consent] asks
     * for the consent screen again (`prompt=consent`): only when the user turns plan use on.
     */
    class Returning(
        val clientId: ClientId,
        val idTokenHint: String?,
        val loginHint: String?,
        val consent: Boolean,
    ) : Authorization {
        override fun toString(): String = "Returning(clientId=$clientId, consent=$consent)"
    }
}

/**
 * The URL that opens [authorization] in the browser for one attempt: [hostId], the loopback
 * [redirectUri] and the attempt's [secrets]. Every value is percent-encoded but for the RFC 3986
 * unreserved characters. [toString] shows only what kind of attempt it is: the URL carries the
 * state, nonce, challenge and possibly an ID token, and is kept out of logs (accounts and sessions,
 * "Credential security").
 */
internal class AuthorizeRequest(
    endpoints: ChatGptEndpoints,
    private val authorization: Authorization,
    hostId: HostId,
    redirectUri: String,
    secrets: AttemptSecrets,
) {
    /** The full authorization URL. */
    val url: String =
        endpoints.authorize.toString() + "?" +
            parameters(authorization, hostId, redirectUri, secrets).joinToString("&") { (name, value) ->
                "$name=${percentEncoded(value)}"
            }

    override fun toString(): String = "AuthorizeRequest($authorization)"
}

private fun parameters(
    authorization: Authorization,
    hostId: HostId,
    redirectUri: String,
    secrets: AttemptSecrets,
): List<Pair<String, String>> {
    val client =
        when (authorization) {
            is Authorization.NewRegistration -> ChatGptEndpoints.DYNAMIC_CLIENT
            is Authorization.Returning -> authorization.clientId.value
        }
    val common =
        listOf(
            "response_type" to "code",
            "client_id" to client,
            "redirect_uri" to redirectUri,
            "scope" to ChatGptEndpoints.SCOPES,
            "resource" to ChatGptEndpoints.RESOURCE,
            "state" to secrets.state,
            "nonce" to secrets.nonce,
            "code_challenge" to secrets.challenge,
            "code_challenge_method" to "S256",
            "ext_agent_host_id" to hostId.value,
        )
    val specific =
        when (authorization) {
            is Authorization.NewRegistration -> {
                listOf("agent_name_hint" to ChatGptEndpoints.AGENT_NAME)
            }

            is Authorization.Returning -> {
                listOfNotNull(
                    authorization.idTokenHint?.let { "id_token_hint" to it },
                    authorization.loginHint?.let { "login_hint" to it },
                    ("prompt" to "consent").takeIf { authorization.consent },
                )
            }
        }
    return common + specific
}

/** [value] as UTF-8 with every byte but the RFC 3986 unreserved characters as `%XX`. */
internal fun percentEncoded(value: String): String =
    buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and BYTE_MASK
            val char = code.toChar()
            if (char in UNRESERVED) {
                append(char)
            } else {
                append('%').append(HEX[code ushr NIBBLE_BITS]).append(HEX[code and LOW_NIBBLE_MASK])
            }
        }
    }

private const val BYTE_MASK = 0xff
private const val LOW_NIBBLE_MASK = 0x0f
private const val NIBBLE_BITS = 4
private const val HEX = "0123456789ABCDEF"
private val UNRESERVED: Set<Char> = (('A'..'Z') + ('a'..'z') + ('0'..'9') + "-._~".toList()).toSet()
