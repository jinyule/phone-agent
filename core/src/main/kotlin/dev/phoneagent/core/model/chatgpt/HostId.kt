package dev.phoneagent.core.model.chatgpt

import java.security.SecureRandom

/**
 * This install's `ext_agent_host_id` (token sharing overview, "A client vs. an agent host"): an
 * opaque, stable identifier of the host, sent with every authorization request. Not a credential
 * and not secret. One of the three documented forms:
 * - `urn:uuid:` and a UUID in lowercase hex ([generate] makes these, version 4);
 * - `urn:ietf:params:oauth:jwk-thumbprint:` with a hash name and a base64url digest (RFC 9278);
 * - `did:key:` and a base58btc multibase key (`z…`); no other DID method.
 *
 * At most [MAX_LENGTH] characters. Loading a saved one goes through [parse] (a file is a boundary).
 */
@JvmInline
public value class HostId private constructor(
    /** The identifier as sent. */
    public val value: String,
) {
    override fun toString(): String = value

    /** Making and reading host ids. */
    public companion object {
        /** The longest host id [parse] accepts. */
        public const val MAX_LENGTH: Int = 255

        /** A new `urn:uuid:` id: a version 4 UUID from 16 bytes of [random] (RFC 9562 §5.4). */
        public fun generate(random: SecureRandom): HostId {
            val bytes = ByteArray(UUID_BYTES)
            random.nextBytes(bytes)
            bytes[VERSION_BYTE] = ((bytes[VERSION_BYTE].toInt() and LOW_NIBBLE) or VERSION_4).toByte()
            bytes[VARIANT_BYTE] = ((bytes[VARIANT_BYTE].toInt() and LOW_SIX_BITS) or VARIANT_RFC).toByte()
            val hex =
                buildString {
                    for (byte in bytes) {
                        val code = byte.toInt() and BYTE
                        append(LOWER_HEX[code ushr NIBBLE_BITS]).append(LOWER_HEX[code and LOW_NIBBLE])
                    }
                }
            val uuid = UUID_GROUPS.runningFold(0, Int::plus).zipWithNext { from, to -> hex.substring(from, to) }
            return HostId(UUID_PREFIX + uuid.joinToString("-"))
        }

        /** [text] as a host id, or `null` when it is none of the three forms or is too long. */
        public fun parse(text: String): HostId? =
            if (text.length <= MAX_LENGTH && FORMS.any { it.matches(text) }) HostId(text) else null

        private const val UUID_PREFIX = "urn:uuid:"
        private const val UUID_BYTES = 16
        private const val VERSION_BYTE = 6
        private const val VARIANT_BYTE = 8
        private const val LOW_NIBBLE = 0x0f
        private const val LOW_SIX_BITS = 0x3f
        private const val VERSION_4 = 0x40
        private const val VARIANT_RFC = 0x80
        private const val BYTE = 0xff
        private const val NIBBLE_BITS = 4
        private const val LOWER_HEX = "0123456789abcdef"

        /** Hex digits per group of the UUID's text form (8-4-4-4-12). */
        private val UUID_GROUPS = listOf(8, 4, 4, 4, 12)

        private val FORMS =
            listOf(
                Regex("urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"),
                Regex("urn:ietf:params:oauth:jwk-thumbprint:[a-z0-9-]+:[A-Za-z0-9_-]+"),
                Regex("did:key:z[1-9A-HJ-NP-Za-km-z]+"),
            )
    }
}
