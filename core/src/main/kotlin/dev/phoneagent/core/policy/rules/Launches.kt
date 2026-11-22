package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.text.isUnicodeSpace
import java.util.Locale

/** What `phone_launch` and `phone_intent` may open (policy-rules.md §2, §7). */
internal object Launches {
    /** The first code past ASCII. */
    private const val ASCII_END = 0x80

    /** `phone_intent kind=settings page=…` values that open harmless pages, exactly as written. */
    private val SAFE_SETTINGS_PAGES =
        setOf("wifi", "bluetooth", "display", "sound", "battery", "date", "locale", "location", "storage", APP_DETAILS)

    /**
     * [uri] has a scheme of [LaunchTarget.Link.SCHEMES] (any case), the whitelist the launch tool and
     * the adapters share, something after it and no whitespace or control character, as the tool
     * checks it: none of the 25 White_Space characters and none of the ISO controls (U+0000–U+001F,
     * U+007F–U+009F; with them, every [Char.isWhitespace] character too). The scheme is ASCII before
     * it is lowercased, so the Kelvin sign U+212A is no `k`. Checked character by character, so input
     * of any length is safe.
     */
    fun linkAllowed(uri: String): Boolean {
        val colon = uri.indexOf(':')
        val scheme = if (colon > 0) uri.substring(0, colon) else ""
        return scheme.all { it.code < ASCII_END } &&
            scheme.lowercase(Locale.ROOT) in LaunchTarget.Link.SCHEMES &&
            colon < uri.length - 1 &&
            uri.none { it.isUnicodeSpace() || it.isISOControl() }
    }

    /** `phone_intent kind=settings` opens a page on the safe list. */
    fun safeSettingsPage(fields: Map<String, String>): Boolean = fields["page"] in SAFE_SETTINGS_PAGES
}
