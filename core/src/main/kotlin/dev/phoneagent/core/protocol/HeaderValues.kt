package dev.phoneagent.core.protocol

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Value encoding of the MCP headers that mirror body values (`Mcp-Name`; Streamable HTTP
 * 2026-07-28 §Value Encoding): a value that is not plain header text travels as
 * `=?base64?<base64 of its UTF-8>?=`, markers exactly so, lowercase.
 */
internal object HeaderValues {
    private const val START = "=?base64?"
    private const val END = "?="

    /**
     * The value [raw] stands for: decoded when it carries the markers, else [raw] itself. `null`
     * when it cannot stand for any value: markers around text that is not base64 of UTF-8, or a
     * plain value with a character other than visible ASCII, space and tab.
     */
    fun decode(raw: String): String? =
        if (raw.length >= START.length + END.length && raw.startsWith(START) && raw.endsWith(END)) {
            base64Utf8(raw.substring(START.length, raw.length - END.length))
        } else {
            raw.takeIf { value -> value.all { it == '\t' || it in ' '..'~' } }
        }

    private fun base64Utf8(encoded: String): String? {
        val bytes =
            try {
                Base64.getDecoder().decode(encoded)
            } catch (
                // The value is malformed, so it matches nothing.
                @Suppress("SwallowedException") notBase64: IllegalArgumentException,
            ) {
                return null
            }
        val decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (
            // The value is malformed, so it matches nothing.
            @Suppress("SwallowedException") notUtf8: CharacterCodingException,
        ) {
            null
        }
    }
}
