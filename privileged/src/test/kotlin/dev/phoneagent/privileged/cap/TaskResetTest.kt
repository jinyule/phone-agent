package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale

/**
 * A start on an agent display never asks the system to reset a task, through the generated Proxy
 * on both start paths: with [Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED] the system goes through
 * the tasks of every display for activities whose affinity is the task's and pulls them into it,
 * or finishes them, so the user's pages could end up on the agent display. The app's warm launch
 * asks for it; the helper hands the system the intent without it, whether the start gets a new task
 * or reuses the display's own.
 */
@RunWith(RobolectricTestRunner::class)
class TaskResetTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** For each path, the flags of every intent handed to the system for the app's warm launch after [scene]. */
    private fun handed(scene: (helper: CapabilityHarness, display: Int) -> Unit): List<String> =
        StartPath.entries.map { path ->
            val started =
                path.start(folder, cold = false) { helper, display ->
                    val target = helper.install(MAIL.packageName)
                    scene(helper, display)
                    StartPath.warm(target)
                }
            "$path: ${started.answer} ${started.flags.map(::hex)}"
        }

    /** What [handed] gives when every path hands the system [flags]. */
    private fun everyPath(flags: Int): List<String> =
        StartPath.entries.map { path ->
            val one = hex(flags)
            "$path: 0 ${if (path == StartPath.AM_AFTER_FAILURE) "[$one, $one]" else "[$one]"}"
        }

    @Test
    fun aWarmLaunchThatGetsANewTaskAsksForNoReset() {
        val sent =
            handed { helper, _ ->
                helper.bridge.atm.tasks += CapabilityHarness.task(76, MAIN, MAIL, visible = false)
            }
        assertEquals(everyPath(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK), sent)
    }

    @Test
    fun aWarmLaunchThatReusesTheDisplaysOwnTaskAsksForNoReset() {
        val sent =
            handed { helper, display ->
                helper.bridge.atm.tasks += CapabilityHarness.task(40, display, MAIL)
            }
        assertEquals(everyPath(Intent.FLAG_ACTIVITY_NEW_TASK), sent)
    }

    private fun hex(flags: Int): String = "0x%08x".format(Locale.ROOT, flags)

    private companion object {
        const val MAIN = TaskRow.MAIN_DISPLAY
        val MAIL = ComponentName("com.mail", "com.mail.Main")
    }
}
