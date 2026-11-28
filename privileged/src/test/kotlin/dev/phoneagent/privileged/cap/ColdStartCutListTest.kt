package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Intent
import dev.phoneagent.privileged.StartResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A cold `startActivity` when the task list was read at its limit (protocol 14), through the
 * generated Proxy as the app calls it: a task of the app may be among those the system left out,
 * so nothing is force-stopped and the answer is [StartResult.COLD_IGNORED]. From protocol 15 the
 * intent keeps [Intent.FLAG_ACTIVITY_CLEAR_TASK] and gets [Intent.FLAG_ACTIVITY_MULTIPLE_TASK]:
 * the system makes a new task for it, so the flag clears no task of the user's. Both start paths
 * send the same flags, and the whole start goes by the one read made before it. What the rows that
 * were read refuse is still refused, and a list one short of the limit is answered as before.
 */
@RunWith(RobolectricTestRunner::class)
class ColdStartCutListTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val helper by lazy { CapabilityHarness(stateDir = folder.root) }

    @After
    fun close() {
        helper.close()
        assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), helper.wire.uncaught)
    }

    /** The app's cold launch intent of [target], with the flags the app sets for it. */
    private fun cold(target: ComponentName): Intent =
        Intent().setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    private fun forceStops(): List<List<String>> = helper.commands.of("am").filter { it.getOrNull(1) == "force-stop" }

    /**
     * For each intent handed to the system: whether it asks to clear the task it lands in, for a
     * task of its own, and for a new one even when the app already has a task.
     */
    private fun startedFlags(): List<String> =
        helper.bridge.atm.started.map { (intent, _) ->
            "clear ${intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0}, " +
                "new ${intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0}, " +
                "multiple ${intent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0}"
        }

    /**
     * A visible task on the main display and one on [display], then [hidden] tasks on the main
     * display that are not visible, all of another app.
     */
    private fun others(
        display: Int,
        hidden: Int,
    ) {
        val tasks = helper.bridge.atm.tasks
        tasks += CapabilityHarness.task(5, MAIN, VIDEO)
        tasks += CapabilityHarness.task(77, display, VIDEO)
        repeat(hidden) { tasks += CapabilityHarness.task(100 + it, MAIN, VIDEO, visible = false) }
    }

    @Test
    fun aColdStartFromACutListStopsNothingAndGetsANewTaskWhetherAnOlderTaskOfTheAppWasReadOrLeftOut() {
        val display = helper.display()
        val target = helper.install(MAIL.packageName)
        others(display, MAX_TASKS - 2)
        // The app's older task holds the user's state on the main screen, hidden behind the others.
        val older = CapabilityHarness.task(76, MAIN, MAIL, visible = false)
        val tasks = helper.bridge.atm.tasks
        tasks.add(MAX_TASKS - 1, older)
        val read = helper.core.startActivity(display, cold(target), 0, true)
        tasks.remove(older)
        tasks.add(older)
        val leftOut = helper.core.startActivity(display, cold(target), 0, true)

        assertEquals(
            "older task read as the last of 100, then left out as the 101st: answers, force-stops, intents",
            listOf(
                "${StartResult.COLD_IGNORED}",
                "${StartResult.COLD_IGNORED}",
                "[]",
                "[clear true, new true, multiple true, clear true, new true, multiple true]",
            ),
            listOf("$read", "$leftOut", "${forceStops()}", "${startedFlags()}"),
        )
    }

    @Test
    fun whatTheRowsOfACutListRefuseIsStillRefused() {
        val display = helper.display()
        val otherAgent = helper.display()
        val target = helper.install(MAIL.packageName)
        others(display, MAX_TASKS - 2)
        val tasks = helper.bridge.atm.tasks
        val visibleOnMain = CapabilityHarness.task(76, MAIN, MAIL)
        tasks.add(1, visibleOnMain)
        val onMain = helper.core.startActivity(display, cold(target), 0, true)
        tasks.remove(visibleOnMain)
        tasks.add(1, CapabilityHarness.task(78, otherAgent, MAIL))
        val onOtherAgent = helper.core.startActivity(display, cold(target), 0, true)

        assertEquals(
            "${MAX_TASKS + 1} tasks: answers, force-stops, intents started",
            listOf("${StartResult.IN_USE_ON_MAIN}", "${StartResult.IN_USE_BY_AGENT}", "[]", "[]"),
            listOf("$onMain", "$onOtherAgent", "${forceStops()}", "${startedFlags()}"),
        )
    }

    @Test
    fun aColdStartFromAListOneShortOfTheLimitIsDoneAsBefore() {
        val display = helper.display()
        val target = helper.install(MAIL.packageName)
        others(display, MAX_TASKS - 3)
        val alone = helper.core.startActivity(display, cold(target), 0, true)
        // One short of the limit again with the app's older task on the main screen: kept, as before.
        val tasks = helper.bridge.atm.tasks
        tasks.removeAt(tasks.lastIndex)
        tasks += CapabilityHarness.task(76, MAIN, MAIL, visible = false)
        val elsewhere = helper.core.startActivity(display, cold(target), 0, true)

        assertEquals(
            "${MAX_TASKS - 1} tasks: answers, force-stops, intents",
            listOf(
                "${StartResult.OK}",
                "${StartResult.COLD_IGNORED}",
                "[[am, force-stop, --user, 0, ${MAIL.packageName}]]",
                "[clear true, new true, multiple false, clear true, new true, multiple true]",
            ),
            listOf("$alone", "$elsewhere", "${forceStops()}", "${startedFlags()}"),
        )
    }

    /** [MAX_TASKS] tasks of another app, the first visible on the main display: the read is cut. */
    private fun cutList() {
        val tasks = helper.bridge.atm.tasks
        tasks += CapabilityHarness.task(5, MAIN, VIDEO)
        repeat(MAX_TASKS - 1) { tasks += CapabilityHarness.task(100 + it, MAIN, VIDEO, visible = false) }
    }

    /** The `am start` the fallback runs for [intent] of [MAIL] on [display], with the flags a new task gets. */
    private fun amStart(
        display: Int,
        vararg intent: String,
    ): List<String> =
        listOf("am", "start", "--user", "0", "--display", "$display", "-n", "com.mail/.Main") +
            intent + listOf("-f", "$COLD_NEW_TASK")

    @Test
    fun aCutColdStartOnABuildWithoutStartActivityAsUserGoesToAmWithTheSameNewTask() {
        val display = helper.display()
        val target = helper.install(MAIL.packageName)
        helper.bridge.activityTaskManagerOverride = ActivityTaskManagerWithoutStart(helper.bridge.atm)
        cutList()
        val answer = helper.core.startActivity(display, cold(target), 0, true)
        assertEquals(
            "answer, then every am command",
            listOf("${StartResult.COLD_IGNORED}", "${listOf(amStart(display))}"),
            listOf("$answer", "${helper.commands.of("am")}"),
        )
    }

    /** `startActivityAsUser` is there but fails through reflection: `am start` gets the same flags. */
    @Test
    fun aCutColdStartWhoseDirectStartFailsGoesToAmWithTheSameNewTask() {
        val display = helper.display()
        val target = helper.install(MAIL.packageName)
        helper.bridge.atm.startUnavailable = true
        val direct = mutableListOf<Int>()
        helper.bridge.atm.onStart = { direct += it.flags }
        cutList()
        val answer = helper.core.startActivity(display, cold(target), 0, true)
        assertEquals(
            "answer, the flags the direct start was handed, every am command",
            listOf("${StartResult.COLD_IGNORED}", "[$COLD_NEW_TASK]", "${listOf(amStart(display))}"),
            listOf("$answer", "$direct", "${helper.commands.of("am")}"),
        )
    }

    @Test
    fun aCutColdLauncherStartThroughAmKeepsItsActionAndCategory() {
        val display = helper.display()
        val target = helper.install(MAIL.packageName)
        helper.bridge.atm.startUnavailable = true
        cutList()
        val launcher =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val answer = helper.core.startActivity(display, launcher, 0, true)
        val expected = amStart(display, "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER)
        assertEquals(
            "answer, every am command, intents the system took",
            listOf("${StartResult.COLD_IGNORED}", "${listOf(expected)}", "[]"),
            listOf("$answer", "${helper.commands.of("am")}", "${helper.bridge.atm.started}"),
        )
    }

    /**
     * The gate, the placement and the force-stop decision all go by the one read made before the
     * start: a read that would no longer be cut right after it changes nothing.
     */
    @Test
    fun theWholeColdStartGoesByOneRead() {
        val display = helper.display()
        val target = helper.install(MAIL.packageName)
        cutList()
        val atm = helper.bridge.atm
        val before = atm.reads
        atm.afterRead = { if (atm.reads == before + 1) atm.tasks.removeAt(atm.tasks.lastIndex) }
        val answer = helper.core.startActivity(display, cold(target), 0, true)
        assertEquals(
            "answer, force-stops, intents, then reads: one before the start, one to see what it made",
            listOf("${StartResult.COLD_IGNORED}", "[]", "[clear true, new true, multiple true]", "2"),
            listOf("$answer", "${forceStops()}", "${startedFlags()}", "${atm.reads - before}"),
        )
    }

    private companion object {
        const val MAIN = TaskRow.MAIN_DISPLAY
        val MAIL = ComponentName("com.mail", "com.mail.Main")
        val VIDEO = ComponentName("com.video", "com.video.Main")

        /** The flags of the app's cold launch intent with the new task the helper asks for. */
        const val COLD_NEW_TASK =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
    }
}
