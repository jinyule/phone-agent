package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import dev.phoneagent.privileged.StartResult
import dev.phoneagent.privileged.cap.CapabilityHarness.Companion.startedBy
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Which task of the agent display counts as the target's own, through the generated Proxy on both
 * start paths, warm and cold. Looking for a task to reuse, the system skips a document task (its
 * base intent asked for [Intent.FLAG_ACTIVITY_NEW_DOCUMENT], with data an ordinary start does not
 * have) and goes on to a task elsewhere started with the same activity, which it moves here, and a
 * cold start's [Intent.FLAG_ACTIVITY_CLEAR_TASK] would clear the user's stack. So such a task, or
 * one whose base intent the system does not report, is not the target's own: the start goes as if
 * the display had none.
 */
@RunWith(RobolectricTestRunner::class)
class OwnTaskPlacementTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** The user's task of [MAIL] on the main display, behind the launcher: not visible. */
    private fun CapabilityHarness.usersMailTask() {
        bridge.atm.tasks += CapabilityHarness.task(76, MAIN, MAIL, visible = false)
    }

    /**
     * For each path, warm then cold: the answer, the force-stops, and whether each intent handed to
     * the system asks for a new task and to clear its task, with [MAIL] installed as [launchMode]
     * and this display's task of it started by [base].
     */
    private fun starts(
        base: Intent?,
        launchMode: Int = ActivityInfo.LAUNCH_MULTIPLE,
    ): List<String> =
        StartPath.entries.flatMap { path ->
            listOf(false, true).map { cold ->
                val started =
                    path.start(folder, cold) { helper, display ->
                        val target = helper.install(MAIL.packageName, launchMode = launchMode)
                        helper.bridge.atm.tasks += CapabilityHarness.task(40, display, MAIL).startedBy(base)
                        helper.usersMailTask()
                        if (cold) StartPath.cold(target) else StartPath.warm(target)
                    }
                "$path cold=$cold: ${started.answer} stops ${started.forceStops} " +
                    "multiple ${started.with(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)} " +
                    "clear ${started.with(Intent.FLAG_ACTIVITY_CLEAR_TASK)}"
            }
        }

    /** What [starts] gives when the start goes as if this display had no task of the app's own. */
    private fun asIfNoOwnTask(): List<String> =
        StartPath.entries.flatMap { path ->
            val sent = if (path == StartPath.AM_AFTER_FAILURE) "[true, true]" else "[true]"
            val kept = if (path == StartPath.AM_AFTER_FAILURE) "[false, false]" else "[false]"
            listOf(
                "$path cold=false: ${StartResult.OK} stops 0 multiple $sent clear $kept",
                "$path cold=true: ${StartResult.COLD_IGNORED} stops 0 multiple $sent clear $sent",
            )
        }

    @Test
    fun aDocumentTaskOfThisDisplayStartedWithTheActivityIsNotItsOwn() {
        assertEquals(asIfNoOwnTask(), starts(document()))
    }

    @Test
    fun aTaskOfThisDisplayWhoseBaseIntentIsNotReportedIsNotItsOwn() {
        assertEquals(asIfNoOwnTask(), starts(base = null))
    }

    @Test
    fun aSingleTaskActivityWhoseOnlyTaskHereIsADocumentIsNotStarted() {
        val refused =
            StartPath.entries.flatMap { path ->
                listOf(false, true).map { "$path cold=$it: ${StartResult.TASK_ELSEWHERE} stops 0 multiple [] clear []" }
            }
        assertEquals(refused, starts(document(), launchMode = ActivityInfo.LAUNCH_SINGLE_TASK))
    }

    @Test
    fun aTaskOfThisDisplayStartedByAnOrdinaryIntentIsStillItsOwn() {
        val reused =
            StartPath.entries.flatMap { path ->
                val sent = if (path == StartPath.AM_AFTER_FAILURE) "[false, false]" else "[false]"
                val cleared = if (path == StartPath.AM_AFTER_FAILURE) "[true, true]" else "[true]"
                listOf(
                    "$path cold=false: ${StartResult.OK} stops 0 multiple $sent clear $sent",
                    "$path cold=true: ${StartResult.COLD_IGNORED} stops 0 multiple $sent clear $cleared",
                )
            }
        assertEquals(reused, starts(Intent(Intent.ACTION_MAIN).setComponent(MAIL)))
    }

    private companion object {
        const val MAIN = TaskRow.MAIN_DISPLAY
        val MAIL = ComponentName("com.mail", "com.mail.Main")

        /** A document of [MAIL]'s, as the app itself could open one on the agent display. */
        fun document(): Intent =
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.test/doc"))
                .setComponent(MAIL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
    }
}
