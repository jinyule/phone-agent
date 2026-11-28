package dev.phoneagent.privileged.cap

import android.app.ActivityManager.RunningTaskInfo
import android.app.TaskInfo
import android.content.ComponentName
import dev.phoneagent.privileged.TaskOnTop
import dev.phoneagent.privileged.TopTaskState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * `taskOnTop` (protocol 11), reached through the generated Proxy as the app reaches it: only the
 * agent's own displays are answered, the main one is not; a list it cannot read is UNKNOWN, and
 * one torn while it is read fails that call; the task, its packages and those of the display's
 * other tasks come from one read of the list, and a task whose base or top activity the system did
 * not report makes that answer incomplete (protocol 12). So does a read cut at the list's limit,
 * which without any task of the display is UNKNOWN (protocol 13).
 */
@RunWith(RobolectricTestRunner::class)
class TaskOnTopTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val helper by lazy { CapabilityHarness(stateDir = folder.root) }

    @After
    fun close() {
        helper.close()
        assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), helper.wire.uncaught)
    }

    private fun TaskOnTop.shown(): String =
        "state $state, task $taskId, packages ${packages?.toList()}, others ${others?.toList()}, complete $complete"

    @Test
    fun onlyTheAgentsOwnDisplaysAreAnsweredNotTheMainOne() {
        val display = helper.display()
        val tasks = helper.bridge.atm.tasks
        tasks += CapabilityHarness.task(5, TaskRow.MAIN_DISPLAY, MAIL)
        tasks += CapabilityHarness.task(6, FOREIGN, VIDEO)
        tasks += CapabilityHarness.task(7, display, NEWS)

        assertEquals(
            listOf(
                "main: state ${TopTaskState.UNKNOWN}, task -1, packages null, others null, complete false",
                "foreign: state ${TopTaskState.UNKNOWN}, task -1, packages null, others null, complete false",
                "ours: state ${TopTaskState.ON_TOP}, task 7, packages [com.news], others [], complete true",
            ),
            listOf(
                "main: ${helper.core.taskOnTop(TaskRow.MAIN_DISPLAY).shown()}",
                "foreign: ${helper.core.taskOnTop(FOREIGN).shown()}",
                "ours: ${helper.core.taskOnTop(display).shown()}",
            ),
        )
        // topTask still answers the main display; taskOnTop is stricter.
        assertEquals(5, helper.core.topTask(TaskRow.MAIN_DISPLAY))
    }

    @Test
    fun aListThatCannotBeReadIsUnknownAndADisplayWithoutTasksEmpty() {
        val display = helper.display()
        helper.bridge.atm.tasks += CapabilityHarness.task(7, display, NEWS)
        // The fields are looked up at the first read: a framework whose TaskInfo changed.
        helper.bridge.taskInfoClass = Any::class.java
        val unreadable = helper.core.taskOnTop(display).shown()
        helper.bridge.taskInfoClass = TaskInfo::class.java
        helper.bridge.atm.tasks
            .clear()

        assertEquals(
            listOf(
                "state ${TopTaskState.UNKNOWN}, task -1, packages null, others null, complete false",
                "state ${TopTaskState.EMPTY}, task -1, packages null, others null, complete false",
            ),
            listOf(unreadable, helper.core.taskOnTop(display).shown()),
        )
    }

    @Test
    fun theTaskAndThePackagesComeFromOneReadOfTheList() {
        val display = helper.display()
        val tasks = helper.bridge.atm.tasks
        // Task 77: a com.picker page on top of com.mail's task; com.video's 76 under it; com.mail
        // also on the main display, which is not the agent display's.
        tasks += CapabilityHarness.task(77, display, PICKER, base = MAIL)
        tasks += CapabilityHarness.task(76, display, VIDEO)
        tasks += CapabilityHarness.task(5, TaskRow.MAIN_DISPLAY, MAIL)
        // The list goes on changing after each read: a second read would see com.browser's 88 on top.
        helper.bridge.atm.afterRead = {
            helper.bridge.atm.afterRead = {}
            tasks.add(0, CapabilityHarness.task(88, display, BROWSER))
        }
        val before = helper.bridge.atm.reads

        val answer = helper.core.taskOnTop(display).shown()

        assertEquals(
            "state ${TopTaskState.ON_TOP}, task 77, packages [com.picker, com.mail], others [com.video], " +
                "complete true; reads 1",
            "$answer; reads ${helper.bridge.atm.reads - before}",
        )
    }

    @Test
    fun aTaskWhoseBaseOrTopActivityIsNotReportedMakesTheAnswerIncomplete() {
        val display = helper.display()
        val tasks = helper.bridge.atm.tasks

        // Task 77, com.picker's page on com.mail's task, on top of 76, of com.video, each time
        // with an activity the system did not report.
        fun answer(
            top: TaskInfo.() -> Unit = {},
            under: TaskInfo.() -> Unit,
        ): String {
            tasks.clear()
            tasks += CapabilityHarness.task(77, display, PICKER, base = MAIL).apply(top)
            tasks += CapabilityHarness.task(76, display, VIDEO).apply(under)
            return helper.core.taskOnTop(display).shown()
        }
        val answers =
            listOf(
                answer {},
                answer {
                    baseActivity = null
                    topActivity = null
                },
                answer { baseActivity = null },
                answer { topActivity = null },
                answer(top = { baseActivity = null }) {},
            )

        val on = "state ${TopTaskState.ON_TOP}, task 77, packages"
        assertEquals(
            listOf(
                "$on [com.picker, com.mail], others [com.video], complete true",
                "$on [com.picker, com.mail], others [], complete false",
                "$on [com.picker, com.mail], others [com.video], complete false",
                "$on [com.picker, com.mail], others [com.video], complete false",
                "$on [com.picker], others [com.video], complete false",
            ),
            answers,
        )
    }

    @Test
    fun aListTornWhileItIsReadFailsThatCallAndTheNextOneAnswers() {
        val display = helper.display()
        helper.bridge.atm.tasks += CapabilityHarness.task(77, display, MAIL)
        helper.bridge.atm.tornReads = 1

        val torn = runCatching { helper.core.taskOnTop(display) }
        val next = helper.core.taskOnTop(display).shown()

        assertEquals(
            "torn: IllegalStateException: the task list changed while it was read; " +
                "next: state ${TopTaskState.ON_TOP}, task 77, packages [com.mail], others [], complete true",
            "torn: ${torn.fold(
                { "answered ${it.shown()}" },
                { "${it.javaClass.simpleName}: ${it.message}" },
            )}; next: $next",
        )
    }

    @Test
    fun aListCutAtTheLimitIsIncompleteThoughEveryTaskOfTheDisplayInItWasRead() {
        val display = helper.display()
        // com.video's 77 on top of the display; com.mail's 76 under it is the 101st task of the
        // list, after 99 on another display, so the read leaves it out.
        tasks(CapabilityHarness.task(77, display, VIDEO), MAX_TASKS - 1, CapabilityHarness.task(76, display, MAIL))

        assertEquals(
            "state ${TopTaskState.ON_TOP}, task 77, packages [com.video], others [], complete false",
            helper.core.taskOnTop(display).shown(),
        )
    }

    @Test
    fun aListCutAtTheLimitWithNoTaskOfTheDisplayInItIsUnknown() {
        val display = helper.display()
        // com.mail's 76 is the 101st task of the list, so the read finds none on the display.
        tasks(null, MAX_TASKS, CapabilityHarness.task(76, display, MAIL))

        assertEquals(
            "state ${TopTaskState.UNKNOWN}, task -1, packages null, others null, complete false",
            helper.core.taskOnTop(display).shown(),
        )
    }

    @Test
    fun aListOneShortOfTheLimitIsAnsweredInFull() {
        val display = helper.display()
        tasks(CapabilityHarness.task(77, display, VIDEO), MAX_TASKS - 3, CapabilityHarness.task(76, display, MAIL))

        assertEquals(
            "state ${TopTaskState.ON_TOP}, task 77, packages [com.video], others [com.mail], complete true; " +
                "${MAX_TASKS - 1} tasks",
            "${helper.core.taskOnTop(display).shown()}; ${helper.bridge.atm.tasks.size} tasks",
        )
    }

    /** The list: [first] when there is one, then [foreign] tasks of com.picker on another display, then [last]. */
    private fun tasks(
        first: RunningTaskInfo?,
        foreign: Int,
        last: RunningTaskInfo,
    ) {
        val tasks = helper.bridge.atm.tasks
        if (first != null) tasks += first
        repeat(foreign) { tasks += CapabilityHarness.task(100 + it, FOREIGN, PICKER) }
        tasks += last
    }

    private companion object {
        const val FOREIGN = 99
        val MAIL = ComponentName("com.mail", "com.mail.Main")
        val VIDEO = ComponentName("com.video", "com.video.Main")
        val NEWS = ComponentName("com.news", "com.news.Main")
        val PICKER = ComponentName("com.picker", "com.picker.Pick")
        val BROWSER = ComponentName("com.browser", "com.browser.Main")
    }
}
