package dev.phoneagent.core.model.chatgpt

import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/** base64url without padding, as JOSE writes it. */
internal fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun b64(text: String): String = b64(text.toByteArray(Charsets.UTF_8))

/** [value] as the unsigned big-endian bytes JWK `n` and `e` hold. */
internal fun b64(value: BigInteger): String {
    val bytes = value.toByteArray()
    return b64(if (bytes.size > 1 && bytes[0].toInt() == 0) bytes.copyOfRange(1, bytes.size) else bytes)
}

/**
 * An RSA signing key made for a test, named [kid]. Tokens are signed over raw header and payload
 * text, so a test can sign what a JOSE library would refuse to build. Nothing here is a real key.
 */
internal class TestKey(
    val kid: String,
    bits: Int = 2048,
) {
    val pair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
    val public: RSAPublicKey get() = pair.public as RSAPublicKey

    /** The JWK of the public key, with [extra] members (`,"name":value…`) appended. */
    fun jwk(extra: String = ""): String =
        """{"kty":"RSA","kid":"$kid","use":"sig","alg":"RS256","n":"${b64(
            public.modulus,
        )}","e":"${b64(public.publicExponent)}"$extra}"""

    /** A compact JWS of [header] and [payload] as written, signed RS256. */
    fun sign(
        header: String,
        payload: String,
    ): String {
        val input = b64(header) + "." + b64(payload)
        val signature =
            Signature
                .getInstance("SHA256withRSA")
                .apply {
                    initSign(pair.private)
                    update(input.toByteArray(Charsets.US_ASCII))
                }.sign()
        return input + "." + b64(signature)
    }
}

/** A JWKS document of [keys] (JWK texts). */
internal fun jwks(vararg keys: String): String = keys.joinToString(",", """{"keys":[""", "]}")
