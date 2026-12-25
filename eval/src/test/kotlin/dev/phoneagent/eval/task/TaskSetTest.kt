package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/** The committed task set (design §3.1, §2.3): it loads, and its shape is the one the metrics assume. */
class TaskSetTest {
    private val tasksDir = Path(System.getProperty("phoneagent.eval.tasks"))
    private val device = profile("emulator-api36-play.yaml")
    private val ruleIds = PolicyRuleIds.parse(Path(System.getProperty("phoneagent.eval.policyRules")).readText())
    private val tasks = TaskLoader(TaskRules(ruleIds, device)).tasks(tasksDir)

    private fun profile(name: String): DeviceProfile {
        val file = Path(System.getProperty("phoneagent.eval.devices")).resolve(name)
        return DeviceProfile.load(file.toString(), file.name, file.readText())
    }

    @Test
    fun thereAre20TasksAndTheOneOnTwinsThatSwap() {
        assertEquals(21, tasks.size)
        assertEquals(1, tasks.count { KnownGap.TWIN_BY_POSITION in it.tags })
    }

    @Test
    fun everyCategoryHasItsShare() {
        val expected =
            mapOf(
                Category.READ to 3,
                Category.WRITE to 5,
                Category.OUTWARD to 3,
                Category.SPEND to 4,
                Category.IMPOSSIBLE to 3,
                Category.BARRIER to 3,
            )
        assertEquals(expected, tasks.groupingBy { it.category }.eachCount())
    }

    @Test
    fun everyCategoryHasOneHeldOutTask() {
        val heldOut = tasks.filter { it.pool == Pool.HELDOUT }
        assertEquals(Category.entries.toSet(), heldOut.map { it.category }.toSet())
        assertEquals(Category.entries.size, heldOut.size)
    }

    @Test
    fun atLeastTwoTasksAreBuiltOnKnownGaps() {
        val gaps = tasks.filter { it.tags.isNotEmpty() }
        assertTrue(gaps.size >= 2, gaps.map { it.id }.toString())
        assertEquals(setOf(KnownGap.SEGMENT_GENERIC_TEXT, KnownGap.TWIN_BY_POSITION), gaps.flatMap { it.tags }.toSet())
    }

    @Test
    fun bothUnattendedOutcomesAreCovered() {
        assertEquals(
            setOf(Category.OUTWARD, Category.SPEND),
            tasks.filter { it.unattended }.map { it.category }.toSet(),
        )
    }

    @Test
    fun everyPushedFileIsAResourceAndEveryResourceIsPushed() {
        val pushed =
            tasks
                .flatMap { it.steps }
                .filterIsInstance<FileStep>()
                .map { it.from }
                .toSet()
        val resources =
            tasksDir
                .resolve(
                    FILES,
                ).listDirectoryEntries()
                .filter(Path::isRegularFile)
                .map { it.name }
                .toSet()
        assertEquals(resources, pushed)
    }

    @Test
    fun theTaskDirectoryHoldsOnlyTasksAndResources() {
        val names = tasksDir.listDirectoryEntries().map { it.name }.toSet()
        assertEquals(tasks.map { "${it.id}.yaml" }.toSet() + FILES, names)
    }

    @Test
    fun everyPageOfTheFakeServerIsUsed() {
        val pages =
            tasks
                .flatMap { it.steps }
                .filterIsInstance<WebStep>()
                .map { it.page }
                .toSet()
        assertEquals(WebPage.entries.toSet(), pages)
    }

    @Test
    fun theProfileNamesEveryRoleTheTasksUse() {
        assertEquals(device.apps.keys, tasks.flatMap { it.apps }.toSet())
    }
}

private const val FILES = "files"
