package dev.phoneagent.app.setup

import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The background screen step while it is not settled whether this phone has one, and why. */
class BackgroundScreenStepTest {
    @Test
    fun `until the helper and accessibility both run, the background screen waits for them and holds nothing up`() {
        val waiting =
            SET_UP.copy(
                permissionGranted = true,
                capability = SurfaceCapability.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, "detail"),
            )
        val expected = StepView(SetupStep.BACKGROUND_SCREEN, StepStatus.TODO, SetupIssue.BACKGROUND_SCREEN_NOT_READY)
        val noHelper = waiting.copy(helperConnected = false)
        val noService = waiting.copy(accessibilityListed = false, accessibilityConnected = false)
        assertRows(
            listOf(
                Triple("no helper", noHelper.step(SetupStep.BACKGROUND_SCREEN), expected),
                Triple("no service", noService.step(SetupStep.BACKGROUND_SCREEN), expected),
            ),
        )
        assertEquals(SetupStep.HELPER, STEPS.evaluate(noHelper).current?.step)
        assertEquals(SetupStep.ACCESSIBILITY, STEPS.evaluate(noService).current?.step)
    }

    @Test
    fun `a check that does not end says so, with only the diagnostics to copy, and a result ends that`() {
        val late = SET_UP.copy(capability = SurfaceCapability.Unknown, probeLate = true)
        assertRows(
            listOf(
                Triple(
                    "late",
                    late.step(SetupStep.BACKGROUND_SCREEN),
                    StepView(
                        SetupStep.BACKGROUND_SCREEN,
                        StepStatus.TODO,
                        SetupIssue.BACKGROUND_SCREEN_CHECK_LATE,
                        listOf(SetupAction.COPY_DIAGNOSTICS),
                    ),
                ),
                Triple(
                    "available since",
                    late
                        .copy(capability = SurfaceCapability.Available(false))
                        .step(SetupStep.BACKGROUND_SCREEN),
                    StepView(SetupStep.BACKGROUND_SCREEN, StepStatus.DONE),
                ),
            ),
        )
    }

    @Test
    fun `how long the background screen check may take is validated`() {
        val max = SetupConfig.MAX_WAIT_MS
        SetupConfig(probeWaitMs = 1)
        SetupConfig(probeWaitMs = max)
        assertRows(
            listOf(0L, max + 1).map { wrong ->
                val refused = runCatching { SetupConfig(probeWaitMs = wrong) }.exceptionOrNull()
                Triple("$wrong", refused is IllegalArgumentException, true)
            },
        )
        assertTrue(SetupConfig().probeWaitMs > SurfaceConfig().capabilityWaitMs)
    }
}
