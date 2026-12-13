package dev.phoneagent.core.model

import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.text.UNICODE_SPACES
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.serializer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.net.URISyntaxException

/**
 * A configured provider (model-layer §2): where to send requests, with which protocol and
 * credential. Validated on construction, so a bad saved profile fails loudly when loaded. Equal
 * when every field is; [copy] makes a variant, validated like a new profile.
 *
 * @param headers the extra headers; [ProviderProfile.headers] keeps a copy of them.
 * @property id stable id, referenced by session logs.
 * @property displayName user-chosen label.
 * @property protocol wire protocol.
 * @property baseUrl `https://host[:port][/path]` without trailing `/`, query, fragment or user info,
 *   and one the HTTP client (OkHttp) parses: a port in 1..65535 and a valid host. Plain `http://`
 *   only for local servers such as Ollama: loopback, private, link-local and unique-local address
 *   literals, `localhost` and `*.local` (no DNS lookup decides it).
 * @property credential how to authenticate; secrets are referenced, never stored here.
 * @property reasoningField Chat Completions response field carrying reasoning (e.g. `reasoning_content`),
 *   or `null` when the provider has none or it is unknown.
 * @property echoReasoning send [reasoningField] content back in later requests.
 * @property preset id of the built-in preset this profile came from, or `null` for a custom one.
 */
@Serializable(with = ProviderProfileSerializer::class)
@Suppress("LongParameterList") // The saved fields; callers name them, as they would a data class's.
public class ProviderProfile(
    public val id: ProviderId,
    public val displayName: String,
    public val protocol: ModelProtocol,
    public val baseUrl: String,
    public val credential: Credential,
    headers: Map<String, String> = emptyMap(),
    public val reasoningField: String? = null,
    public val echoReasoning: Boolean = false,
    public val preset: String? = null,
) {
    /**
     * Extra non-secret request headers, with values the HTTP client accepts (tab and printable
     * ASCII); names that look like credentials (containing `key`, `token`, `secret`, `auth` or
     * `cookie`) are refused. A read-only copy of the map the profile was made with, taken before it
     * is checked: later changes to that map reach no profile. [toString] shows names only. A
     * ChatGPT plan sign-in has none: its requests carry the adapter's own headers only.
     */
    public val headers: Map<String, String> = buildMap { putAll(headers) }

    init {
        require(displayName.isNotBlank()) { "Provider $id: displayName must not be blank" }
        baseUrlProblem(baseUrl)?.let { throw IllegalArgumentException("Provider $id: $it") }
        headerProblem(this.headers)?.let { throw IllegalArgumentException("Provider $id: $it") }
        require(protocol != ModelProtocol.EXTERNAL) { "Provider $id: EXTERNAL is not a provider protocol" }
        require(credential !is Credential.ChatGptPlan || protocol == ModelProtocol.OPENAI_RESPONSES) {
            "Provider $id: ChatGPT plan sign-in only works with the Responses protocol"
        }
        require(credential !is Credential.ChatGptPlan || this.headers.isEmpty()) {
            "Provider $id: ChatGPT plan sign-in sends no extra headers"
        }
        require(reasoningField == null || protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS) {
            "Provider $id: reasoningField applies to Chat Completions only"
        }
        require(!echoReasoning || reasoningField != null) { "Provider $id: echoReasoning needs reasoningField" }
    }

    /** This profile with the given fields changed; throws [IllegalArgumentException] like the constructor. */
    @Suppress("LongParameterList") // One parameter per field, as a data class's copy has.
    public fun copy(
        id: ProviderId = this.id,
        displayName: String = this.displayName,
        protocol: ModelProtocol = this.protocol,
        baseUrl: String = this.baseUrl,
        credential: Credential = this.credential,
        headers: Map<String, String> = this.headers,
        reasoningField: String? = this.reasoningField,
        echoReasoning: Boolean = this.echoReasoning,
        preset: String? = this.preset,
    ): ProviderProfile =
        ProviderProfile(id, displayName, protocol, baseUrl, credential, headers, reasoningField, echoReasoning, preset)

    override fun equals(other: Any?): Boolean = other is ProviderProfile && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    /** Header values are left out: some providers put account identifiers there. */
    override fun toString(): String =
        "ProviderProfile(id=$id, displayName=$displayName, protocol=$protocol, baseUrl=$baseUrl, " +
            "credential=$credential, headers=${headers.keys}, reasoningField=$reasoningField, " +
            "echoReasoning=$echoReasoning, preset=$preset)"

    private fun fields(): List<Any?> =
        listOf(id, displayName, protocol, baseUrl, credential, headers, reasoningField, echoReasoning, preset)
}

/**
 * The saved form of a [ProviderProfile]: the same fields, names and defaults, so saved profiles
 * read back as they were written. Reading goes through the constructor, which copies and checks.
 */
@Serializable
@SerialName("dev.phoneagent.core.model.ProviderProfile")
private data class SavedProfile(
    val id: ProviderId,
    val displayName: String,
    val protocol: ModelProtocol,
    val baseUrl: String,
    val credential: Credential,
    val headers: Map<String, String> = emptyMap(),
    val reasoningField: String? = null,
    val echoReasoning: Boolean = false,
    val preset: String? = null,
)

/** Writes and reads a [ProviderProfile] as its [SavedProfile]. */
internal object ProviderProfileSerializer : KSerializer<ProviderProfile> {
    override val descriptor: SerialDescriptor = serializer<SavedProfile>().descriptor

    override fun serialize(
        encoder: Encoder,
        value: ProviderProfile,
    ) {
        val saved =
            SavedProfile(
                value.id,
                value.displayName,
                value.protocol,
                value.baseUrl,
                value.credential,
                value.headers,
                value.reasoningField,
                value.echoReasoning,
                value.preset,
            )
        encoder.encodeSerializableValue(serializer<SavedProfile>(), saved)
    }

    override fun deserialize(decoder: Decoder): ProviderProfile {
        val saved = decoder.decodeSerializableValue(serializer<SavedProfile>())
        return ProviderProfile(
            saved.id,
            saved.displayName,
            saved.protocol,
            saved.baseUrl,
            saved.credential,
            saved.headers,
            saved.reasoningField,
            saved.echoReasoning,
            saved.preset,
        )
    }
}

/** Why [url] cannot be a base URL, or `null` when it can. Never echoes [url]: it may hold a secret. */
private fun baseUrlProblem(url: String): String? {
    val uri = if (BASE_URL.matches(url)) parsed(url) else null
    return when {
        uri == null || uri.host == null -> "baseUrl must be http(s)://host[/path] without trailing '/'"

        uri.rawUserInfo != null -> "baseUrl must not carry user info; use `credential`"

        // The adapters and the probe build their URLs with OkHttp; what it refuses fails here.
        url.toHttpUrlOrNull() == null -> "baseUrl must have a valid host and a port in 1..65535"

        uri.scheme == "http" && !isLocalHost(uri.host) -> "plain http is only for local servers"

        else -> null
    }
}

private fun parsed(url: String): URI? =
    try {
        URI(url)
    } catch (ignored: URISyntaxException) {
        // Its message quotes the URL; the caller reports the shape problem instead.
        null
    }

/** `http(s)://host[/path]` without whitespace (any of [UNICODE_SPACES]) or a trailing `/`. */
private val BASE_URL = Regex("https?://[^$UNICODE_SPACES/?#]+(/[^$UNICODE_SPACES?#]*[^$UNICODE_SPACES?#/])?")

/** How a provider authenticates (model-layer §4). Secrets live in the credential store. */
@Serializable
public sealed interface Credential {
    /** A user-supplied API key. */
    @Serializable
    @SerialName("api_key")
    public data class ApiKey(
        /** Where the key is stored. */
        val secretRef: SecretRef,
    ) : Credential

    /** "Sign in with ChatGPT" token sharing (model-layer §4.2). */
    @Serializable
    @SerialName("chatgpt_plan")
    public data class ChatGptPlan(
        /** Where the sign-in session (tokens, client id) is stored. */
        val sessionRef: SecretRef,
    ) : Credential

    /** No authentication (local servers). */
    @Serializable
    @SerialName("none")
    public data object None : Credential
}

/**
 * Key of an entry in the credential store. Not secret itself, so it may appear in logs; the
 * secret it names never does (fixtures show `{{credential:1}}`).
 */
@Serializable
@JvmInline
public value class SecretRef(
    /** Opaque, non-blank. */
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "SecretRef must not be blank" }
    }

    override fun toString(): String = value
}
