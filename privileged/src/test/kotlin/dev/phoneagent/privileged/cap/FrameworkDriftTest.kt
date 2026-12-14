package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import dev.phoneagent.privileged.DisplayResult
import dev.phoneagent.privileged.StartResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A hidden framework API that changed shape (a field gone, a field of another class, an answer of
 * another type) is a capability that is unavailable: the call reports its failure value, and
 * nothing unplanned reaches the Binder boundary.
 */
@RunWith(RobolectricTestRunner::class)
class FrameworkDriftTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val helper by lazy { CapabilityHarness(stateDir = folder.root) }

    @After
    fun close() {
        helper.close()
        assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), helper.wire.uncaught)
    }

    private fun settingsOnMain(): ComponentName {
        val settings =
            helper.install(
                "com.android.settings",
                filter = CapabilityHarness.filter(Settings.ACTION_SETTINGS),
            )
        helper.bridge.atm.tasks += CapabilityHarness.task(1, TaskRow.MAIN_DISPLAY, settings, visible = false)
        return settings
    }

    @Test
    fun aTaskListWithoutARequiredFieldIsUnavailable() {
        settingsOnMain()
        val display = helper.display()
        helper.bridge.taskInfoClass = Any::class.java
        assertEquals(-1, helper.core.topTask(TaskRow.MAIN_DISPLAY))
        assertFalse(helper.core.moveTask(1, display))
        assertEquals(StartResult.ERROR, helper.core.startActivity(display, Intent(Settings.ACTION_SETTINGS), 0, false))
        assertEquals("nothing was started", emptyList<Pair<Intent, Int>>(), helper.bridge.atm.started)
    }

    @Test
    fun taskFieldsThatDoNotReadTheReportedTasksAreUnavailable() {
        settingsOnMain()
        val display = helper.display()
        helper.bridge.taskInfoClass = ForeignTaskInfo::class.java
        assertEquals(-1, helper.core.topTask(TaskRow.MAIN_DISPLAY))
        assertEquals(StartResult.ERROR, helper.core.startActivity(display, Intent(Settings.ACTION_SETTINGS), 0, false))
    }

    @Test
    fun aStartAnswerThatIsNotANumberIsAnErrorAndIsNotRetried() {
        helper.install("com.android.settings", filter = CapabilityHarness.filter(Settings.ACTION_SETTINGS))
        val display = helper.display()
        helper.bridge.atm.startResult = "started"
        assertEquals(StartResult.ERROR, helper.core.startActivity(display, Intent(Settings.ACTION_SETTINGS), 0, false))
        assertEquals("asked once", 1, helper.bridge.atm.started.size)
        assertEquals("no second start through am", emptyList<List<String>>(), helper.commands.of("am"))
    }

    @Test
    fun anImePolicyThatReadsBackAsSomethingElseFailsTheDisplay() {
        helper.bridge.wm.imeReadBack = "local"
        assertEquals(DisplayResult.FAILED, helper.display())
    }

    @Test
    fun anInjectionAnswerThatIsNotABooleanIsAFailedInjection() {
        val display = helper.display()
        assertTrue("display created: $display", display >= 0)
        helper.bridge.input.answer = "injected"
        assertFalse(helper.core.injectKey(display, android.view.KeyEvent.KEYCODE_BACK))
        assertEquals(1, helper.bridge.input.injected)
    }

    @Test
    fun aTaskListWithoutVisibleRequestedIsReadByWhatIsVisible() {
        val mail = helper.install("com.mail")
        val display = helper.display()
        helper.bridge.taskInfoClass = TaskInfoWithoutVisibleRequested::class.java
        val shown = TasksOf(listOf(TaskInfoWithoutVisibleRequested(10, TaskRow.MAIN_DISPLAY, mail, isVisible = true)))
        helper.bridge.activityTaskManagerOverride = shown

        assertEquals(
            StartResult.IN_USE_ON_MAIN,
            helper.core.startActivity(display, Intent().setComponent(mail), 0, false),
        )
        assertEquals("nothing was started", emptyList<Intent>(), shown.started)

        val hidden = TasksOf(listOf(TaskInfoWithoutVisibleRequested(10, TaskRow.MAIN_DISPLAY, mail, isVisible = false)))
        helper.bridge.activityTaskManagerOverride = hidden

        assertEquals(StartResult.OK, helper.core.startActivity(display, Intent().setComponent(mail), 0, false))
        assertEquals(1, hidden.started.size)
        val row = TaskTable(helper.bridge).rows().single()
        assertFalse("visible", row.visible)
        assertFalse("visible requested", row.visibleRequested)
    }

    @Test
    fun aVisibleRequestedOfAnotherTypeIsUnavailable() {
        val mail = helper.install("com.mail")
        val display = helper.display()
        helper.bridge.taskInfoClass = TaskInfoWithIntVisibleRequested::class.java
        val tasks = TasksOf(listOf(TaskInfoWithIntVisibleRequested(10, TaskRow.MAIN_DISPLAY, mail)))
        helper.bridge.activityTaskManagerOverride = tasks

        assertEquals(StartResult.ERROR, helper.core.startActivity(display, Intent().setComponent(mail), 0, false))
        assertEquals("nothing was started", emptyList<Intent>(), tasks.started)
    }

    /** The task fields of a build whose `TaskInfo` has `isVisible` and no `isVisibleRequested`. */
    @Suppress("unused") // Read through reflection only.
    class TaskInfoWithoutVisibleRequested(
        @JvmField var taskId: Int,
        @JvmField var displayId: Int,
        @JvmField var topActivity: ComponentName?,
        @JvmField var isVisible: Boolean,
    ) {
        @JvmField var baseActivity: ComponentName? = topActivity

        @JvmField var userId = 0

        @JvmField var topActivityType = 1

        @JvmField var realActivity: ComponentName? = topActivity
    }

    /** The task fields of a build whose `isVisibleRequested` is an Int, not a Boolean. */
    @Suppress("unused") // Read through reflection only.
    class TaskInfoWithIntVisibleRequested(
        @JvmField var taskId: Int,
        @JvmField var displayId: Int,
        @JvmField var topActivity: ComponentName?,
    ) {
        @JvmField var baseActivity: ComponentName? = topActivity

        @JvmField var userId = 0

        @JvmField var isVisible = false

        @JvmField var isVisibleRequested = 1
    }

    /** Stands in for `IActivityTaskManager`: reports [tasks] and records each start. */
    @Suppress("unused") // Called through reflection only, with the framework's signatures.
    class TasksOf(
        private val tasks: List<Any>,
    ) {
        val started = mutableListOf<Intent>()

        fun getTasks(
            maxNum: Int,
            filterOnlyVisibleRecents: Boolean,
            keepIntentExtra: Boolean,
            displayId: Int,
        ): List<Any> = tasks

        @Suppress("LongParameterList") // Signature of IActivityTaskManager.startActivityAsUser.
        fun startActivityAsUser(
            caller: Any?,
            callingPackage: String?,
            callingFeatureId: String?,
            intent: Intent,
            resolvedType: String?,
            resultTo: Any?,
            resultWho: String?,
            requestCode: Int,
            flags: Int,
            profilerInfo: Any?,
            options: Any?,
            userId: Int,
        ): Int {
            started += intent
            return 0
        }
    }

    /** A class with the task fields' names that is not the class of the tasks `getTasks` reports. */
    @Suppress("unused") // Read through reflection only.
    class ForeignTaskInfo {
        @JvmField var taskId = 0

        @JvmField var displayId = 0

        @JvmField var topActivity: ComponentName? = null

        @JvmField var baseActivity: ComponentName? = null
    }
}
