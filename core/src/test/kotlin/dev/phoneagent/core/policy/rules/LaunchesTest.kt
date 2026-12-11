package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.LaunchTarget
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class LaunchesTest {
    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "https://example.com/a",
            "HTTPS://example.com",
            "http://x",
            "geo:0,0?q=西湖",
            "mailto:a@example.com",
            "market://details?id=a.b",
        ],
    )
    fun `web, map, mail and store links open`(link: String) {
        assertTrue(Launches.linkAllowed(link), link)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "intent:#Intent;component=cmb.pb/.Main;end",
            "alipays://platformapi/startapp",
            "android-app://com.icbc/x",
            "weixin://dl/scan",
            "file:///sdcard/a.apk",
            "https:",
            "https://a b",
            ":https",
            "example.com",
            "",
        ],
    )
    fun `other links do not`(link: String) {
        assertFalse(Launches.linkAllowed(link), link)
    }

    @Test
    fun `every scheme of the shared whitelist opens, in any case`() {
        for (scheme in LaunchTarget.Link.SCHEMES) {
            assertTrue(Launches.linkAllowed("$scheme:x"), scheme)
            assertTrue(Launches.linkAllowed("${scheme.uppercase()}:x"), scheme)
        }
    }

    @Test
    fun `a scheme is read in ASCII, so the Kelvin sign is no k`() {
        val kelvin = String(Character.toChars(KELVIN))
        assertAll(
            { assertFalse(Launches.linkAllowed("mar${kelvin}et://details?id=a.b"), "Kelvin sign") },
            { assertTrue(Launches.linkAllowed("MARKET://details?id=a.b"), "ASCII capitals") },
        )
    }

    @Test
    fun `a control character anywhere in a link refuses it`() {
        val cells =
            CONTROLS.flatMap { code ->
                val control = String(Character.toChars(code))
                val name = "U+" + code.toString(HEX).uppercase().padStart(4, '0')
                listOf(
                    "inside" to "https://a.com/x${control}y",
                    "at the end" to "https://a.com/x$control",
                    "after the scheme" to "https:$control//a.com",
                ).map { (where, link) -> { assertFalse(Launches.linkAllowed(link), "$name $where") } }
            }
        assertAll(cells)
    }

    @Test
    fun `only listed settings pages are safe, written exactly`() {
        assertTrue(Launches.safeSettingsPage(mapOf("page" to "wifi")))
        assertTrue(Launches.safeSettingsPage(mapOf("page" to "app_details", "package" to "com.tencent.mm")))
        assertFalse(Launches.safeSettingsPage(mapOf("page" to "WIFI")))
        assertFalse(Launches.safeSettingsPage(mapOf("page" to "accessibility")))
        assertFalse(Launches.safeSettingsPage(emptyMap()))
    }
}

/** KELVIN SIGN, which lowercases to an ASCII `k`. */
private const val KELVIN = 0x212A

/** The ISO control characters: U+0000–U+001F and U+007F–U+009F. */
private val CONTROLS: List<Int> = (0x00..0x1F) + (0x7F..0x9F)

private const val HEX = 16
