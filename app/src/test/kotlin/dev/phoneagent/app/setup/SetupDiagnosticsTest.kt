package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupDiagnosticsTest {
    private fun text(
        facts: SetupFacts,
        nowMs: Long = 0,
    ) = SetupDiagnostics.text(facts, STEPS.evaluate(facts), nowMs, VERSION)

    @Test
    fun `the diagnostics list every step, the last launch and the capability`() {
        val facts =
            NO_HELPER.copy(
                lastRefused = true,
                launch = LaunchReport(LaunchKind.UNAUTHORIZED, 1_000, 2, 1),
                capability = SurfaceCapability.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, "detail"),
            )
        assertEquals(
            """
            phoneagent-setup 1
            app=1203 sdk=36
            mode=MAIN_SCREEN reason=NONE
            WIFI=DONE
            DEVELOPER_OPTIONS=DONE
            WIRELESS_DEBUGGING=DONE
            PAIRING=DONE
            HELPER=TODO issue=UNAUTHORIZED_PERSISTENT
            PERMISSION=NOT_NEEDED
            ACCESSIBILITY=DONE
            BACKGROUND_SCREEN=WORKING
            launch=UNAUTHORIZED repeats=2 early_exits=1 ago_s=12
            refused=true capability=PRIVILEGE_NOT_READY

            """.trimIndent(),
            text(facts, nowMs = 13_999),
        )
    }

    @Test
    fun `without a launch or a capability source they say NONE`() {
        val lines = text(SET_UP).lines()
        assertTrue(lines.contains("launch=NONE"))
        assertTrue(lines.contains("refused=false capability=NONE"))
    }

    @Test
    fun `a launch reported after now counts as just now`() {
        val facts = SET_UP.copy(launch = report(LaunchKind.LAUNCHED, atMs = 5_000))
        assertTrue(text(facts, nowMs = 1_000).lines().contains("launch=LAUNCHED repeats=1 early_exits=0 ago_s=0"))
    }

    @Test
    fun `each capability has its name, and the probe's detail never shows`() {
        val detail = "SecurityException at /data/app/~~x==/base.apk:5555 code 123456"
        val rows =
            listOf(
                SurfaceCapability.Unknown to "UNKNOWN",
                SurfaceCapability.Available(false) to "AVAILABLE",
                SurfaceCapability.Available(true) to "AVAILABLE_CONCURRENT",
                SurfaceCapability.Unavailable(SurfaceUnavailableReason.PROBE_FAILED, detail) to "PROBE_FAILED",
                SurfaceCapability.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, detail) to "CREATE_FAILED",
            )
        assertRows(
            rows.map { (capability, name) ->
                val text = text(SET_UP.copy(capability = capability))
                Triple("$capability", text.lines().last { it.isNotEmpty() }, "refused=false capability=$name")
            },
        )
        assertFalse(text(SET_UP.copy(capability = rows[3].first)).contains("SecurityException"))
    }

    @Test
    fun `every token after the header is a key with an enum name, a number or a boolean`() {
        val token = Regex("""([a-z_]+|[A-Z_]+)=([A-Z][A-Z0-9_]*|\d+|true|false)""")
        val samples =
            listOf(
                SET_UP,
                NO_HELPER.copy(
                    wifi = null,
                    wirelessDebugging = null,
                    launch = report(LaunchKind.TOO_MANY_EARLY_EXITS, 3, 10),
                ),
                NO_HELPER.copy(sdk = 30, accessibilityListed = false, capability = SurfaceCapability.Unknown),
            )
        val stray =
            samples.flatMap { facts ->
                text(facts, nowMs = 99_000)
                    .lines()
                    .drop(1)
                    .filter {
                        it.isNotEmpty()
                    }.flatMap { it.split(' ') }
                    .filterNot(token::matches)
            }
        assertEquals(emptyList<String>(), stray)
    }

    private companion object {
        const val VERSION = 1203L
    }
}
