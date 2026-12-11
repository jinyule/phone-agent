package dev.phoneagent.app.debug

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.debug.HelperSelfCheck.Request
import dev.phoneagent.app.helper.FakeHelper
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.app.testing.threadsLeft
import dev.phoneagent.privileged.ProbeKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

/** The display and launch self-checks when a helper call throws instead of answering. */
@RunWith(AndroidJUnit4::class)
class SelfCheckFailureTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Runs [scenario] the way the receiver does; returns what the broadcast finished with, once each. */
    private fun broadcast(
        helper: FakeHelper,
        scenario: String,
    ): String {
        val finished = mutableListOf<String>()
        HelperSelfCheck.report({
            HelperSelfCheck.run(context, HelperState.Connected(helper, FakeHelper.PID), Request(scenario))
        }) {
            finished += it
        }
        return finished.single()
    }

    private fun displayThreads(): Set<Thread> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.name == "debug-agent-display" && it.isAlive }
            .toSet()

    /**
     * A createDisplay that keeps in [made] the display threads started since [before], then throws: a
     * display starts its own thread right before it asks for a display, so [made] holds just that one.
     */
    private fun noDisplay(
        before: Set<Thread>,
        made: MutableSet<Thread>,
    ): () -> Int =
        {
            made += displayThreads() - before
            error("no display today")
        }

    /** The display's own thread, [made], and what of it is left once it had [HANG_SECONDS] to stop after close. */
    private fun stopped(made: Set<Thread>): List<Any> = listOf(made.size, threadsLeft(HANG_SECONDS, made))

    private fun logged(block: () -> Unit): List<String> {
        ShadowLog.clear()
        block()
        return ShadowLog.getLogsForTag("PhoneAgentSelfCheck").map { it.msg }
    }

    @Test
    fun aProbeThatThrowsFailsTheDisplayCheckByNameAndStillReleases() {
        val helper = FakeHelper().apply { onProbe = { throw IllegalStateException("probe broke") } }
        var verdict = ""
        val lines = logged { verdict = broadcast(helper, "display") }
        assertTrue(verdict, verdict.startsWith("FAIL") && verdict.contains("probe"))
        assertTrue(
            "the step names the exception: $lines",
            lines.any {
                it.startsWith("probe: FAILED") &&
                    it.contains("probe broke")
            },
        )
        assertEquals("releaseAll", helper.calls.last())
    }

    @Test
    fun aCreateDisplayThatThrowsFailsTheDisplayCheckByNameAndStillReleases() {
        val made = mutableSetOf<Thread>()
        val helper =
            FakeHelper().apply {
                onProbe = { Bundle().apply { putBoolean(ProbeKeys.OK, true) } }
                onCreateDisplay = noDisplay(displayThreads(), made)
            }
        var verdict = ""
        val lines = logged { verdict = broadcast(helper, "display") }
        assertTrue(verdict, verdict.startsWith("FAIL") && verdict.contains("createDisplay"))
        assertEquals("the display's own thread, stopped", listOf(1, emptyList<String>()), stopped(made))
        assertTrue("$lines", lines.any { it.startsWith("createDisplay: FAILED") && it.contains("no display today") })
        assertEquals("releaseAll", helper.calls.last())
    }

    @Test
    fun aCreateDisplayThatThrowsFailsTheLaunchCheckByNameAndStillReleases() {
        val made = mutableSetOf<Thread>()
        val helper = FakeHelper().apply { onCreateDisplay = noDisplay(displayThreads(), made) }
        val verdict = broadcast(helper, "launch")
        assertTrue(verdict, verdict.startsWith("FAIL") && verdict.contains("createDisplay"))
        assertEquals("the display's own thread, stopped", listOf(1, emptyList<String>()), stopped(made))
        assertEquals("releaseAll", helper.calls.last())
    }

    @Test
    fun aReleaseAllThatThrowsAfterTheLaunchCheckIsAFailNotACrash() {
        val helper =
            FakeHelper(failRelease = IllegalStateException("release broke")).apply {
                onCreateDisplay = { throw IllegalStateException("no display today") }
            }
        val verdict = broadcast(helper, "launch")
        assertTrue(verdict, verdict.startsWith("FAIL") && verdict.contains("releaseAll"))
    }

    private companion object {
        /** Only ends a run whose display thread never stops: it stops shortly after close. */
        const val HANG_SECONDS = 120L
    }
}
