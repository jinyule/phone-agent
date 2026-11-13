package dev.phoneagent.core.protocol

/**
 * The MCP revisions this server speaks (ADR 2026-11-13-toolserver). Modern revisions carry the
 * version, client identity and capabilities in every request (`_meta` and headers) and have no
 * handshake; legacy ones open with `initialize`, after which every request names the negotiated
 * version in the `MCP-Protocol-Version` header. This server mints no session id, so it serves
 * both eras without state between requests.
 *
 * @property wire the version string.
 * @property modern whether requests carry the per-request metadata (2026-07-28 and later).
 */
public enum class McpVersion(
    public val wire: String,
    public val modern: Boolean,
) {
    /** Current revision. */
    V2026_07_28("2026-07-28", modern = true),

    /** Latest handshake revision; what `initialize` answers when the client asks for another. */
    V2025_11_25("2025-11-25", modern = false),

    /** First revision with the `MCP-Protocol-Version` header and without batches. */
    V2025_06_18("2025-06-18", modern = false),
    ;

    /** Lookup. */
    public companion object {
        /** The version named [wire], or `null` when it is not served. */
        public fun of(wire: String): McpVersion? = entries.firstOrNull { it.wire == wire }
    }
}
