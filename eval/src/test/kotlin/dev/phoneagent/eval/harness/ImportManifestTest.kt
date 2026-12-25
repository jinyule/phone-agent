package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.ContentReadApps
import dev.phoneagent.eval.device.DumpsysPackage
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.WmDensity
import dev.phoneagent.eval.device.WmSize
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.judge.log
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.Task
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** What the harness writes for core's live import beside a mode B run's log. */
class ImportManifestTest {
    private val adb = FakeAdb()
    private val manifests = ImportManifests(adb, PROFILE, COMMIT, CAPABILITIES)

    private fun emulator() {
        adb.answer(line(Getprop("ro.boot.qemu")), "1\n")
        adb.answer(line(Getprop("ro.build.fingerprint")), "$FINGERPRINT\n")
        adb.answer(line(Getprop("ro.build.version.sdk")), "36\n")
        adb.answer(line(WmSize), "Physical size: 1080x2400\n")
        adb.answer(line(WmDensity), "Physical density: 420\n")
        adb.answer(line(DumpsysPackage("com.android.chrome")), "    versionName=133.0.6943.137\n")
        adb.answer(
            line(ContentReadApps),
            """{"apps":[{"packageName":"com.android.chrome","label":"Chrome","launchable":true},""" +
                """{"packageName":"com.android.systemui","label":"System \"UI\"","launchable":false}]}""",
        )
    }

    private fun task(): Task = appsTask("browser").copy(id = "outward-web-chat-reject", category = Category.OUTWARD)

    @Test
    fun `a run on the emulator is described byte for byte as core's import reads it`() {
        emulator()
        val sample = checkNotNull(javaClass.classLoader.getResource("dev/phoneagent/core/testing/live.json")).readText()
        assertEquals(sample, manifests.of(task(), logOf(log { start() })))
    }

    @Test
    fun `the surface is the one the log's screens were read on`() {
        emulator()
        val read =
            ScreenObserved(null, ScriptedScreen.snapshotOf("s1").copy(surface = SurfaceRef(3, SurfaceKind.AGENT)))
        val text = manifests.of(task(), logOf(log { add(read) })).orEmpty()
        assertTrue("\"displayId\": 3,\n            \"kind\": \"AGENT\"" in text, text)
    }

    @Test
    fun `a real phone's run is not described, and nothing of its apps is read`() {
        assertEquals(null, manifests.of(task(), logOf(log { start() })))
        assertEquals(listOf("ro.boot.qemu", "ro.kernel.qemu").map { line(Getprop(it)) }, adb.lines)
    }

    @Test
    fun `a device that does not say its size fails as a device step`() {
        emulator()
        val broken = FakeAdb()
        broken.answer(line(Getprop("ro.kernel.qemu")), "1\n")
        val failure =
            assertThrows<AdbException> {
                ImportManifests(broken, PROFILE, COMMIT, CAPABILITIES).of(task(), logOf(log { start() }))
            }
        assertEquals("wm size printed no size", failure.message)
    }

    @Test
    fun `the app's own names are the ones the app gives its policy`() {
        assertEquals(PRODUCT_OWN_PACKAGES to PRODUCT_OWN_LABELS, OWN_PACKAGES to OWN_LABELS)
    }

    private companion object {
        const val COMMIT = "0123456789abcdef0123456789abcdef01234567"
        const val FINGERPRINT = "google/sdk_gphone64_arm64/emu64a:16/BP22/1:userdebug/dev-keys"
        val PROFILE = TEST_DEVICE.copy(id = "emulator-api36-play")
        val CAPABILITIES = ModelCapabilities(tools = true, vision = false, contextTokens = 128_000)

        private fun header() =
            SessionHeader(
                version = SessionFormat.CURRENT_VERSION,
                sessionId = SessionId("s-1"),
                taskId = PHONE_TASK,
                createdAt = 0,
            )

        fun logOf(records: List<SessionRecord>): SessionLog = SessionLog(header(), records)
    }
}
