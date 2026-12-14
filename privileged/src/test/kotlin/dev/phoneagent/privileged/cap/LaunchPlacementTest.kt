package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import dev.phoneagent.privileged.StartResult
import dev.phoneagent.privileged.cap.CapabilityHarness.Companion.showing
import dev.phoneagent.privileged.cap.CapabilityHarness.Companion.startedWith
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Where a `startActivity` on an agent display puts the activity (protocol 15), through the
 * generated Proxy as the app calls it: never into a task on another display. The system takes
 * this display's task started with the same activity first, and otherwise such a task elsewhere,
 * which it moves here; so an ordinary activity whose task may be elsewhere goes with
 * [Intent.FLAG_ACTIVITY_MULTIPLE_TASK] (a new task), and one that always reuses its task is not
 * started at all ([StartResult.TASK_ELSEWHERE]).
 */
@RunWith(RobolectricTestRunner::class)
class LaunchPlacementTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val helper by lazy { CapabilityHarness(stateDir = folder.root) }
    private val display by lazy { helper.display() }

    @After
    fun close() {
        helper.close()
        assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), helper.wire.uncaught)
    }

    /** The app's warm launch intent of [target], with the flags the app sets for it, and [extra] flags. */
    private fun warm(
        target: ComponentName,
        extra: Int = 0,
    ): Intent =
        Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or extra)

    private fun cold(target: ComponentName): Intent =
        Intent().setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    private val tasks get() = helper.bridge.atm.tasks

    /** The user's task of [MAIL] on the main display, behind the launcher: not visible. */
    private fun usersMailTask() {
        tasks += CapabilityHarness.task(76, MAIN, MAIL, visible = false)
    }

    /** This display's own task, started with [root]. */
    private fun ownTask(root: ComponentName = MAIL) {
        tasks += CapabilityHarness.task(40, display, MAIL).startedWith(root)
    }

    /** [MAX_TASKS] tasks of another app on the main display: the read is cut. */
    private fun cutList() {
        repeat(MAX_TASKS) { tasks += CapabilityHarness.task(100 + it, MAIN, VIDEO, visible = false) }
    }

    private fun start(
        intent: Intent,
        cold: Boolean = false,
    ): Int = helper.core.startActivity(display, intent, 0, cold)

    /** Whether each intent handed to the system asks for a new task. */
    private fun newTasks(): List<Boolean> =
        helper.bridge.atm.started
            .map { (intent, _) -> intent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0 }

    /** The answer, then whether each intent handed to the system asks for a new task. */
    private fun started(
        intent: Intent,
        cold: Boolean = false,
    ): String {
        val answer = start(intent, cold)
        return "$answer ${newTasks()}"
    }

    /** The answer, every `am` command, and how many intents went to the system. */
    private fun refused(
        intent: Intent,
        cold: Boolean = false,
    ): String {
        val answer = start(intent, cold)
        return "$answer ${helper.commands.of("am")} ${helper.bridge.atm.started.size}"
    }

    private val ok = "${StartResult.OK}"
    private val elsewhere = "${StartResult.TASK_ELSEWHERE} [] 0"

    @Test
    fun anActivityWithItsOwnTaskOnThisDisplayReusesItEvenWithTheUsersTaskElsewhere() {
        val target = helper.install(MAIL.packageName)
        ownTask()
        usersMailTask()
        assertEquals("$ok [false]", started(warm(target)))
    }

    @Test
    fun anActivityWhoseTaskIsElsewhereGetsANewTask() {
        val target = helper.install(MAIL.packageName)
        usersMailTask()
        assertEquals("$ok [true]", started(warm(target)))
    }

    @Test
    fun anActivityGetsANewTaskWhenTheReadIsCut() {
        val target = helper.install(MAIL.packageName)
        cutList()
        assertEquals("$ok [true]", started(warm(target)))
    }

    @Test
    fun aTaskOfThisDisplayStartedWithAnotherActivityOfTheAppIsNotItsOwn() {
        val target = helper.install(MAIL.packageName)
        ownTask(root = ComponentName(MAIL.packageName, "com.mail.Inbox"))
        usersMailTask()
        assertEquals("$ok [true]", started(warm(target)))
    }

    @Test
    fun anActivityWithNoTaskAnywhereIsStartedAsItIs() {
        val target = helper.install(MAIL.packageName)
        tasks += CapabilityHarness.task(5, MAIN, VIDEO)
        assertEquals("$ok [false]", started(warm(target)))
    }

    @Test
    fun theAmFallbackAsksForTheSameNewTask() {
        val target = helper.install(MAIL.packageName)
        helper.bridge.atm.startUnavailable = true
        val alone = start(warm(target))
        usersMailTask()
        val taken = start(warm(target))
        val flags =
            helper.commands.of("am").map { command ->
                val value = command[command.indexOf("-f") + 1].toInt()
                value and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0
            }
        assertEquals(
            "answers, then whether each am start asks for a new task",
            "$ok $ok [false, true]",
            "$alone $taken $flags",
        )
    }

    @Test
    fun aColdStartWithTheTaskElsewhereGetsANewTaskAndStopsNothing() {
        val target = helper.install(MAIL.packageName)
        usersMailTask()
        val answer = start(cold(target), cold = true)
        val flags =
            helper.bridge.atm.started.map { (intent, _) ->
                "clear ${intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0}, " +
                    "multiple ${intent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0}"
            }
        assertEquals(
            "${StartResult.COLD_IGNORED} [] [clear true, multiple true]",
            "$answer ${helper.commands.of("am")} $flags",
        )
    }

    @Test
    fun aColdStartWhoseForceStopDoesNotSucceedStillStartsTheAppAndSaysSo() {
        // The app has no task elsewhere, so the force-stop is tried; it fails, then cannot run.
        val target = helper.install(MAIL.packageName)
        val answers =
            listOf(CommandResult(1, "Error"), CommandResult(-1, "")).map { stop ->
                helper.commands.answer = { command ->
                    if (command.getOrNull(1) == "force-stop") stop else CommandResult(0, "")
                }
                start(cold(target), cold = true)
            }
        val stops = helper.commands.of("am").count { it.getOrNull(1) == "force-stop" }

        assertEquals(
            "answers, force-stops tried, starts",
            "${listOf(StartResult.COLD_IGNORED, StartResult.COLD_IGNORED)} 2 2",
            "$answers $stops ${helper.bridge.atm.started.size}",
        )
    }

    @Test
    fun aSingleTaskActivityWhoseTaskIsElsewhereIsNotStarted() {
        val target = helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        usersMailTask()
        assertEquals(elsewhere, refused(warm(target)))
    }

    @Test
    fun aSingleInstanceActivityWhoseTaskIsElsewhereIsNotStarted() {
        val target = helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_INSTANCE)
        usersMailTask()
        assertEquals(elsewhere, refused(warm(target)))
    }

    @Test
    fun aDocumentNeverActivityWhoseTaskIsElsewhereIsNotStarted() {
        val target = helper.install(MAIL.packageName, documentLaunchMode = ActivityInfo.DOCUMENT_LAUNCH_NEVER)
        usersMailTask()
        assertEquals(elsewhere, refused(warm(target)))
    }

    @Test
    fun aSingleTaskActivityIsNotStartedFromACutRead() {
        val target = helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        cutList()
        assertEquals(elsewhere, refused(warm(target)))
    }

    @Test
    fun aSingleTaskActivityWithItsOwnTaskOnThisDisplayIsStartedAsItIs() {
        val target = helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        ownTask()
        usersMailTask()
        assertEquals("$ok [false]", started(warm(target)))
    }

    @Test
    fun anAliasIsJudgedByTheActivityItNames() {
        helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        val alias =
            helper.install(
                MAIL.packageName,
                activity = "com.mail.Launcher",
                targetActivity = MAIL.className,
                launchMode = ActivityInfo.LAUNCH_SINGLE_TASK,
            )
        usersMailTask()
        val refusedThere = refused(warm(alias))
        ownTask()
        val startedHere = start(warm(alias))
        assertEquals(
            "the user's task elsewhere, then also this display's own, both started with the named activity",
            "$elsewhere $ok",
            "$refusedThere $startedHere",
        )
    }

    @Test
    fun aColdStartRefusedForATaskElsewhereStopsNothing() {
        val target = helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        // Started with the app's activity, though another app's is on top and at its base now.
        tasks += CapabilityHarness.task(76, MAIN, VIDEO, visible = false).startedWith(MAIL)
        assertEquals(elsewhere, refused(cold(target), cold = true))
    }

    @Test
    fun aColdStartWithATaskElsewhereStartedWithTheAppStopsNothingOnEitherPath() {
        val answers =
            StartPath.entries.map { path ->
                path.start(folder, cold = true) { helper, _ ->
                    val target = helper.install(MAIL.packageName)
                    // Started with the app's activity, though another app's is on top and at its base now.
                    val usersTask = CapabilityHarness.task(76, MAIN, VIDEO, visible = false)
                    helper.bridge.atm.tasks += usersTask.startedWith(MAIL)
                    StartPath.cold(target)
                }
            }
        assertEquals(
            "answer, force-stops and whether each intent handed to the system asks for a new task, per path",
            StartPath.entries.map {
                val each = if (it == StartPath.AM_AFTER_FAILURE) "[true, true]" else "[true]"
                "${StartResult.COLD_IGNORED} 0 $each"
            },
            answers.map { "${it.answer} ${it.forceStops} ${it.with(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)}" },
        )
    }

    @Test
    fun anAppTheUserIsOpeningOnTheMainScreenIsInUseThereBeforeItIsShown() {
        val target = helper.install(MAIL.packageName)
        val single = helper.install(MAIL.packageName, "com.mail.Single", launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        // The user tapped the app on the main screen; its window is not drawn yet.
        tasks += CapabilityHarness.task(76, MAIN, MAIL, visible = false).showing()
        assertEquals(
            "warm, cold, and an activity that reuses its task",
            List(3) { "${StartResult.IN_USE_ON_MAIN} [] 0" },
            listOf(refused(warm(target)), refused(cold(target), cold = true), refused(warm(single))),
        )
    }

    @Test
    fun aSingleTaskActivityTheUserHasOpenOnTheMainScreenIsInUseThereRatherThanElsewhere() {
        val target = helper.install(MAIL.packageName, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        tasks += CapabilityHarness.task(76, MAIN, MAIL)
        assertEquals("${StartResult.IN_USE_ON_MAIN} [] 0", refused(warm(target)))
    }

    @Test
    fun aTaskOfThisDisplayStartedWithAnotherActivityIsNoTaskElsewhere() {
        val target = helper.install(MAIL.packageName)
        val single = helper.install(MAIL.packageName, "com.mail.Single", launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)
        ownTask(root = ComponentName(MAIL.packageName, "com.mail.Inbox"))
        assertEquals(
            "the ordinary activity, then the single task one",
            "$ok [false] $ok [false, false]",
            "${started(warm(target))} ${started(warm(single))}",
        )
    }

    @Test
    fun aDocumentIntoExistingAlwaysGetsANewTask() {
        val target =
            helper.install(MAIL.packageName, documentLaunchMode = ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING)
        ownTask()
        assertEquals("$ok [true]", started(warm(target)))
    }

    @Test
    fun aDocumentAlwaysGetsANewTask() {
        val target = helper.install(MAIL.packageName, documentLaunchMode = ActivityInfo.DOCUMENT_LAUNCH_ALWAYS)
        ownTask()
        assertEquals("$ok [true]", started(warm(target)))
    }

    @Test
    fun anIntentAskingForADocumentGetsANewTask() {
        val target = helper.install(MAIL.packageName)
        ownTask()
        assertEquals("$ok [true]", started(warm(target, extra = Intent.FLAG_ACTIVITY_NEW_DOCUMENT)))
    }

    @Test
    fun anAdjacentWindowIsNeverAskedFor() {
        val target = helper.install(MAIL.packageName)
        val direct = start(warm(target, extra = Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
        helper.bridge.atm.startUnavailable = true
        val fallback = start(warm(target, extra = Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
        val sent =
            helper.bridge.atm.started
                .map { (intent, _) -> intent.flags }
        val am = helper.commands.of("am").map { it[it.indexOf("-f") + 1].toInt() }
        val adjacent = (sent + am).map { it and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT != 0 }
        assertEquals(
            "answers, then whether the direct start and am start ask for it",
            "$ok $ok [false, false]",
            "$direct $fallback $adjacent",
        )
    }

    private companion object {
        const val MAIN = TaskRow.MAIN_DISPLAY
        val MAIL = ComponentName("com.mail", "com.mail.Main")
        val VIDEO = ComponentName("com.video", "com.video.Main")
    }
}
