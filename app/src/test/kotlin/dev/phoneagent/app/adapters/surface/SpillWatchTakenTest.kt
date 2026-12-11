package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.CHAT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.MAIL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.core.ports.SnapshotOptions
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The user taking a task that was moved back to the agent display: what was muted
 * for the task is unmuted, not only the pages on it as it is taken.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchTakenTest {
    private val rig = SpillRig()

    /** Task 7 spills with [top] on [base] and is moved back; in the next action the user takes it, [takenTop] on it. */
    private suspend fun SpillWatch.spilledThenTaken(
        top: String,
        base: String,
        takenTop: String,
    ) {
        rig.inner.during = { rig.up(rig.spill.copy(packageName = top, basePackage = base)) }
        act(rig.tap, null, judged = null)
        rig.system.now = SINCE + 10_000
        rig.inner.during = {
            rig.helper.arrivals +=
                rig.spill.copy(packageName = takenTop, basePackage = base, from = AGENT, at = SINCE + 10_300)
        }
        act(rig.tap, null, judged = null)
    }

    @Test
    fun aPermissionDialogMutedWithItsAppIsUnmutedOnceTheUserTakesTheApp() =
        runTest(timeout = 30.seconds) {
            // The dialog was closed as the user took the app.
            rig.watch(this).spilledThenTaken(top = PERMISSIONS, base = CHAT, takenTop = CHAT)

            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(mapOf(PERMISSIONS to false, CHAT to false), rig.helper.muted)
        }

    @Test
    fun aBrowserPageMutedWithItsAppIsUnmutedOnceTheUserTakesTheApp() =
        runTest(timeout = 30.seconds) {
            // The custom tab was closed as the user took the app.
            rig.watch(this).spilledThenTaken(top = BROWSER, base = CHAT, takenTop = CHAT)

            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(false, rig.helper.muted[BROWSER])
        }

    @Test
    fun anAppTakenWithTheSamePagesIsUnmuted() =
        runTest(timeout = 30.seconds) {
            // The control to the two cells above: the dialog is still up.
            rig.watch(this).spilledThenTaken(top = PERMISSIONS, base = CHAT, takenTop = PERMISSIONS)

            assertEquals(emptyList<String>(), rig.held.mutes())
        }

    @Test
    fun anotherTaskTakenLeavesTheTaskMovedBackMuted() =
        runTest(timeout = 30.seconds) {
            val watch = rig.watch(this)
            rig.inner.during = { rig.up(rig.spill.copy(packageName = PERMISSIONS, basePackage = CHAT)) }
            watch.act(rig.tap, null, judged = null)
            rig.system.now = SINCE + 10_000
            rig.held.mute(MAIL)
            rig.inner.during = {
                rig.helper.arrivals += rig.spill.copy(9, MAIL, basePackage = MAIL, from = AGENT, at = SINCE + 10_300)
            }

            watch.act(rig.tap, null, judged = null)

            assertEquals(listOf(PERMISSIONS, CHAT), rig.held.mutes())
        }

    @Test
    fun aTakeTheLateCheckReadsAfterItsWindowIsUnmutedOnce() =
        runTest(timeout = 30.seconds) {
            // The late check reads it after the first window ended, and leaves it to the second watch,
            // which reads it again; an app moved back meanwhile is muted after that.
            rig.held.muteMoved(9, listOf(MAIL))
            val watch = rig.watch(this)
            watch.act(rig.tap, null, judged = null)
            rig.system.now = SINCE + 5_999
            var read = false
            rig.helper.onCall = { call ->
                if (call == "mainArrivals $SINCE" && !read) {
                    read = true
                    rig.system.now = SINCE + 6_002
                    rig.helper.arrivals += rig.spill.copy(9, MAIL, basePackage = MAIL, from = AGENT, at = SINCE + 6_001)
                }
            }
            rig.inner.during = { rig.up(rig.spill.copy(packageName = MAIL, basePackage = MAIL, at = SINCE + 6_100)) }

            watch.act(rig.tap, null, judged = null)
            watch.snapshot(SnapshotOptions())

            assertEquals(1, rig.helper.calls.count { it == "setAudioMuted $MAIL false" })
            assertEquals(listOf(MAIL), rig.held.mutes())
            assertEquals(true, rig.helper.muted[MAIL])
        }

    @Test
    fun aTakeReadAfterTheWindowOfALongActionIsUnmuted() =
        runTest(timeout = 30.seconds) {
            // The user takes task 9 during the action, stamped a second after its window;
            // the read after the action sees it, and unmutes it however late it came.
            rig.held.mute(MAIL)
            rig.inner.during = {
                rig.up(rig.spill.copy(taskId = 9, packageName = MAIL, from = AGENT, at = SINCE + 7_000))
            }

            rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(false, rig.helper.muted[MAIL])
        }

    @Test
    fun aTakeReadAfterTheWindowUnmutesWhatWasMutedForTheTaskAndWhatIsOnItThen() =
        runTest(timeout = 30.seconds) {
            // The action's clock is past the window as well, and the task shows another
            // app's page as it is taken; both its packages get their sound back.
            rig.held.muteMoved(9, listOf(MAIL))
            rig.held.mute(NEW_PAGE)
            rig.inner.during = {
                rig.system.now = SINCE + 7_500
                rig.up(rig.spill.copy(taskId = 9, packageName = NEW_PAGE, from = AGENT, at = SINCE + 7_000))
            }

            rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(mapOf(MAIL to false, NEW_PAGE to false), rig.helper.muted)
        }

    private companion object {
        const val BROWSER = "com.android.chrome"
        const val PERMISSIONS = "com.google.android.permissioncontroller"
        const val NEW_PAGE = "com.newpage"
    }
}
