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
                refusals = 2,
                launch = LaunchReport(LaunchKind.UNAUTHORIZED, 1_000, 2, 1),
                capability = SurfaceCapability.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, "detail"),
                pairing = PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE, withoutNotifications = true),
                notificationsOn = false,
                pairingChannelQuiet = true,
                pairingChannelOff = true,
                unpairing = UnpairStage.KEY_LEFT,
                keyLeft = true,
            )
        val pairing =
            "pairing=SEARCHING pairing_problem=WRONG_CODE pairing_without_notifications=true notifications=false " +
                "pairing_channel_quiet=true pairing_channel_off=true unpairing=KEY_LEFT"
        assertEquals(
            """
            phoneagent-setup 1
            app=1203 sdk=36
            mode=MAIN_SCREEN reason=NONE
            WIFI=DONE
            DEVELOPER_OPTIONS=DONE
            WIRELESS_DEBUGGING=DONE
            PAIRING=TODO issue=PAIRING_NOTIFICATIONS_OFF
            HELPER=TODO issue=UNAUTHORIZED_PERSISTENT
            PERMISSION=NOT_NEEDED
            ACCESSIBILITY=DONE
            BACKGROUND_SCREEN=TODO issue=BACKGROUND_SCREEN_NOT_READY
            $pairing
            key_left=true agreed=true launches_stopped=false stop_unsaved=false
            launch=UNAUTHORIZED repeats=2 early_exits=1 ago_s=12
            refusals=2 capability=PRIVILEGE_NOT_READY

            """.trimIndent(),
            text(facts, nowMs = 13_999),
        )
    }

    @Test
    fun `without a launch, a capability source or a pairing problem they say NONE`() {
        val lines = text(SET_UP).lines()
        assertTrue(lines.contains("launch=NONE"))
        assertTrue(lines.contains("refusals=0 capability=NONE"))
        val pairing =
            "pairing=IDLE pairing_problem=NONE pairing_without_notifications=false notifications=true " +
                "pairing_channel_quiet=false pairing_channel_off=false unpairing=NONE"
        assertTrue(lines.contains(pairing))
    }

    @Test
    fun `once the user stopped the automatic steps they say so, and why no helper runs`() {
        val stopped = text(NO_HELPER.copy(autoSetupAgreed = false, launchesStopped = true)).lines()
        assertTrue("$stopped", stopped.contains("key_left=false agreed=false launches_stopped=true stop_unsaved=false"))
        assertTrue("$stopped", stopped.contains("HELPER=TODO issue=LAUNCHES_STOPPED"))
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
                Triple("$capability", text.lines().last { it.isNotEmpty() }, "refusals=0 capability=$name")
            },
        )
        assertFalse(text(SET_UP.copy(capability = rows[3].first)).contains("SecurityException"))
    }

    @Test
    fun `every token after the header is an enum name, a number or a boolean, and only fixed keys count`() {
        val token = Regex("""([a-z_]+|[A-Z_]+)=([A-Z][A-Z0-9_]*|\d+|true|false)""")
        val detail = "SecurityException at /data/app/~~x==/base.apk:5555 code 123456"
        val samples =
            listOf(
                SET_UP,
                NO_HELPER.copy(
                    wifi = null,
                    wirelessDebugging = null,
                    launch = report(LaunchKind.TOO_MANY_EARLY_EXITS, 3, 10),
                ),
                NO_HELPER.copy(sdk = 30, accessibilityListed = false, capability = SurfaceCapability.Unknown),
                NO_HELPER.copy(pairing = PairingState(PairingStage.PAIRING, PairingProblem.KEY_STORE_FAILED)),
                NO_HELPER.copy(
                    refusals = 4,
                    launch = LaunchReport(LaunchKind.UNEXPECTED_FAILURE, 1_000, 2, 1),
                    capability = SurfaceCapability.Unavailable(SurfaceUnavailableReason.PROBE_FAILED, detail),
                ),
            )
        val tokens =
            samples.flatMap { facts ->
                text(facts, nowMs = 99_000)
                    .lines()
                    .drop(1)
                    .filter { it.isNotEmpty() }
                    .flatMap { it.split(' ') }
            }
        assertEquals(emptyList<String>(), tokens.filterNot(token::matches))
        // Counts, relative seconds and versions; a new number needs its meaning fixed here first.
        val counted = tokens.filter { it.substringAfter('=').all(Char::isDigit) }.map { it.substringBefore('=') }
        assertEquals(setOf("app", "sdk", "repeats", "early_exits", "ago_s", "refusals"), counted.toSet())
    }

    private companion object {
        const val VERSION = 1203L
    }
}
