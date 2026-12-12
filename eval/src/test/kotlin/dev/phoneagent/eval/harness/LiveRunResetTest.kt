package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.DumpsysAlarm
import dev.phoneagent.eval.device.SettingsGet
import dev.phoneagent.eval.device.SettingsPut
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.evidence.RunMode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows

/** What a run's reset leaves, however the run went, keeps the batch's journal for the next batch. */
@Timeout(60)
internal class LiveRunResetTest : LiveRunBench() {
    @Test
    fun `a setup that fails as a device step, its reset leaving the task's setting, keeps the baseline`() {
        ready(runs = 1)
        font(putBack = false)
        adb.answer(line(DumpsysAlarm), out("", exit = 1, stderr = "can't find service: alarm"), out(""))
        val end = runFont { _, _ -> error("never runs") }
        assertTrue("t could not be set up" in end.batch.stop.orEmpty(), end.toString())
        assertEquals("1.0", journal().left()?.settings?.get(FONT))
        assertEquals(
            1,
            end.teardown.count { it.startsWith("the reset after t left: setting back $FONT") },
            end.toString(),
        )
    }

    @Test
    fun `a reset that throws before it finished keeps the baseline for the next batch, and the failure is thrown`() {
        ready(runs = 1)
        font(putBack = true)
        adb.effect(line(SettingsPut(FONT, "1.0"))) { throw ResetBroke() }
        assertThrows<ResetBroke> { runFont { _, _ -> RunOutcome(record(RunMode.A, wallMs = 5), null) } }
        assertEquals("1.0", journal().left()?.settings?.get(FONT))
    }

    @Test
    fun `a run whose setup ended is reset once, after it ran`() {
        ready(runs = 1)
        font(putBack = true)
        val putBack = line(SettingsPut(FONT, "1.0"))
        val atRun = mutableListOf<Int>()
        val end =
            runFont { _, _ ->
                atRun += adb.lines.count { it == putBack }
                RunOutcome(record(RunMode.A, wallMs = 5), null)
            }
        assertEquals(listOf(0), atRun, "the setting was put back before the run began")
        assertEquals(1, adb.lines.count { it == putBack }, end.toString())
    }

    private fun runFont(runner: ModeRunner): LiveEnd =
        runBlocking {
            live().run(APK, APK_SHA256, DIGEST, listOf(PlannedRun(FONT_TASK, RunMode.A, 1))) {
                BatchRunners(mapOf(RunMode.A to runner), {}) {}
            }
        }

    /** [FONT] on the device, 1.0 until the task's setup puts 1.3, and back once 1.0 is put when [putBack]. */
    private fun font(putBack: Boolean) {
        var font = "1.0"
        adb.state(line(SettingsGet(FONT))) { out("$font\n") }
        adb.effect(line(SettingsPut(FONT, "1.3"))) { font = "1.3" }
        if (putBack) {
            adb.effect(line(SettingsPut(FONT, "1.0"))) { font = "1.0" }
        } else {
            adb.answer(line(SettingsPut(FONT, "1.0")), out("", exit = 1, stderr = "unavailable"))
        }
    }

    /** A reset that breaks other than as a device step: the test's own failure, which nothing else throws. */
    private class ResetBroke : RuntimeException("the reset broke")
}
