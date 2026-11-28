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
 * the system makes a new task for it, so the flag clears no task of the user's. What the rows that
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

    private companion object {
        const val MAIN = TaskRow.MAIN_DISPLAY
        val MAIL = ComponentName("com.mail", "com.mail.Main")
        val VIDEO = ComponentName("com.video", "com.video.Main")
    }
}
