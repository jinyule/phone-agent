package dev.phoneagent.privileged.cap

import dev.phoneagent.privileged.StartResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchGateTest {
    private val target = "com.example.shop"
    private val agent = 7
    private val otherAgent = 8
    private val agentDisplays = setOf(agent, otherAgent)
    private val user = 0

    private fun task(
        taskId: Int,
        displayId: Int,
        pkg: String = target,
        visible: Boolean = false,
        userId: Int = user,
    ) = TaskRow(taskId, displayId, listOf(pkg), topActivity = "$pkg.Main", userId = userId, visible = visible)

    private fun refuse(vararg tasks: TaskRow) =
        LaunchGate.refuse(tasks.toList(), listOf(target), agent, agentDisplays, user)

    @Test
    fun anAppNobodyUsesMayStart() {
        assertNull(refuse())
        assertNull("a background task on the main screen does not block", refuse(task(1, TaskRow.MAIN_DISPLAY)))
        assertNull("our own display does not block", refuse(task(1, agent, visible = true)))
    }

    @Test
    fun anAppVisibleOnTheMainScreenIsNotTaken() {
        assertEquals(StartResult.IN_USE_ON_MAIN, refuse(task(1, TaskRow.MAIN_DISPLAY, visible = true)))
    }

    @Test
    fun anAppInATransitionOnTheMainScreenIsNotTakenEitherWay() {
        val opening = task(1, TaskRow.MAIN_DISPLAY).copy(visibleRequested = true)
        val leaving = task(1, TaskRow.MAIN_DISPLAY, visible = true).copy(visibleRequested = false)
        assertEquals("requested, not yet shown", StartResult.IN_USE_ON_MAIN, refuse(opening))
        assertEquals("shown, no longer requested", StartResult.IN_USE_ON_MAIN, refuse(leaving))
        assertNull(
            "requested on another app's task",
            refuse(task(1, TaskRow.MAIN_DISPLAY, pkg = "com.example.other").copy(visibleRequested = true)),
        )
    }

    @Test
    fun anAppOnAnotherAgentDisplayBelongsToThatTask() {
        assertEquals(StartResult.IN_USE_BY_AGENT, refuse(task(1, otherAgent)))
    }

    @Test
    fun theUsersScreenWinsOverAnotherAgentDisplay() {
        val reason = refuse(task(1, otherAgent), task(2, TaskRow.MAIN_DISPLAY, visible = true))
        assertEquals(StartResult.IN_USE_ON_MAIN, reason)
    }

    @Test
    fun otherAppsDoNotBlock() {
        assertNull(refuse(task(1, TaskRow.MAIN_DISPLAY, pkg = "com.example.other", visible = true)))
    }

    @Test
    fun aCopyInAnotherUserDoesNotBlock() {
        assertNull(refuse(task(1, TaskRow.MAIN_DISPLAY, visible = true, userId = 10)))
    }

    @Test
    fun aTaskOfAnUnknownUserBlocks() {
        val unknown = task(1, TaskRow.MAIN_DISPLAY, visible = true, userId = TaskRow.UNKNOWN_USER)
        assertEquals(StartResult.IN_USE_ON_MAIN, refuse(unknown))
    }

    @Test
    fun everyCandidatePackageIsChecked() {
        val tasks = listOf(task(1, TaskRow.MAIN_DISPLAY, pkg = "com.example.browser", visible = true))
        val candidates = listOf(target, "com.example.browser")
        assertEquals(StartResult.IN_USE_ON_MAIN, LaunchGate.refuse(tasks, candidates, agent, agentDisplays, user))
    }

    private fun coldStart(
        vararg tasks: TaskRow,
        cut: Boolean = false,
    ) = LaunchGate.coldStart(TaskRead(tasks.toList(), cut), target, agent, user)

    @Test
    fun aColdStartRestartsWhenEveryTaskIsOnThisDisplay() {
        assertEquals(LaunchGate.ColdStart.RESTART, coldStart())
        assertEquals(LaunchGate.ColdStart.RESTART, coldStart(task(1, agent)))
    }

    @Test
    fun aColdStartKeepsTheProcessWhenTheAppHasTasksElsewhere() {
        listOf(TaskRow.MAIN_DISPLAY, otherAgent).forEach { display ->
            val decision = coldStart(task(1, agent), task(2, display))
            assertEquals("display $display", LaunchGate.ColdStart.KEEP_PROCESS, decision)
        }
    }

    @Test
    fun aColdStartCountsATaskElsewhereStartedWithTheAppThoughAnotherAppIsAtBothEnds() {
        val other = "com.example.other"

        fun startedWith(root: String) =
            TaskRow(2, TaskRow.MAIN_DISPLAY, listOf(other), userId = user, realActivity = root)
        assertEquals(
            "started with its launcher activity, another of its activities, a longer package's, another app's",
            listOf(
                LaunchGate.ColdStart.KEEP_PROCESS,
                LaunchGate.ColdStart.KEEP_PROCESS,
                LaunchGate.ColdStart.RESTART,
                LaunchGate.ColdStart.RESTART,
            ),
            listOf(
                coldStart(startedWith("$target/$target.Main")),
                coldStart(startedWith("$target/.Settings")),
                coldStart(startedWith("$target.extra/.Main")),
                coldStart(startedWith("$other/.Main")),
            ),
        )
    }

    @Test
    fun aColdStartIgnoresAnotherUsersCopy() {
        assertEquals(LaunchGate.ColdStart.RESTART, coldStart(task(1, TaskRow.MAIN_DISPLAY, userId = 10)))
    }

    @Test
    fun aColdStartFromACutReadKeepsTheProcessWhateverTheRowsShow() {
        assertEquals(
            "no row, a row on this display, a row elsewhere",
            List(3) { LaunchGate.ColdStart.KEEP_PROCESS },
            listOf(
                coldStart(cut = true),
                coldStart(task(1, agent), cut = true),
                coldStart(task(1, agent), task(2, TaskRow.MAIN_DISPLAY), cut = true),
            ),
        )
    }

    private val root = "$target/$target.Main"

    /** A task of [pkg] on [displayId] started with [realActivity], as a [document] or not. */
    private fun rooted(
        displayId: Int,
        realActivity: String? = root,
        pkg: String = target,
        userId: Int = user,
        document: Boolean? = false,
    ) = TaskRow(1, displayId, listOf(pkg), userId = userId, realActivity = realActivity, document = document)

    /** [LaunchGate.placement] of the target as [kind] for [tasks]. */
    private fun placement(
        kind: TaskTarget.Kind,
        vararg tasks: TaskRow,
        cut: Boolean = false,
    ) = LaunchGate.placement(TaskRead(tasks.toList(), cut), TaskTarget(target, root, kind), agent, user)

    /** The placement of each kind for the same [tasks], STANDARD, DOCUMENT, REUSES. */
    private fun placements(
        vararg tasks: TaskRow,
        cut: Boolean = false,
    ) = TaskTarget.Kind.entries.map { placement(it, *tasks, cut = cut) }

    @Test
    fun withNoTaskOfTheAppAnywhereOnlyADocumentGetsANewTask() {
        assertEquals(
            listOf(LaunchGate.Placement.AS_IS, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.AS_IS),
            placements(rooted(TaskRow.MAIN_DISPLAY, "com.example.other/.Main", pkg = "com.example.other")),
        )
    }

    @Test
    fun aTaskOfTheAppElsewhereGetsANewTaskOrARefusal() {
        val expected = listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE)
        assertEquals("on the main display", expected, placements(rooted(TaskRow.MAIN_DISPLAY)))
        assertEquals("on another agent display", expected, placements(rooted(otherAgent)))
        assertEquals("of an unknown user", expected, placements(rooted(0, userId = TaskRow.UNKNOWN_USER)))
    }

    @Test
    fun aTaskElsewhereCountsByItsPackageAndByTheActivityItWasStartedWith() {
        val expected = listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE)
        assertEquals("the package, started with another activity", expected, placements(rooted(0, "$target/.Other")))
        assertEquals("the package, root unknown", expected, placements(rooted(0, realActivity = null)))
        assertEquals(
            "another package on top and at the base, started with the target's activity",
            expected,
            placements(rooted(0, pkg = "com.example.other")),
        )
        assertEquals(
            "another package on top and at the base, started with another activity of the target's",
            expected,
            placements(rooted(0, "$target/.Other", pkg = "com.example.other")),
        )
        assertEquals(
            "another package on top and at the base, started with a longer package's activity",
            listOf(LaunchGate.Placement.AS_IS, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.AS_IS),
            placements(rooted(0, "$target.extra/.Main", pkg = "com.example.other")),
        )
    }

    @Test
    fun aTaskElsewhereWithTheAppOnlyOnTopIsTheAppsForThePlacementAndTheColdStart() {
        val other = "com.example.other"
        // Another app's task with one of the app's pages opened on top of it, as a mail page over a browser.
        val elsewhere =
            TaskRow(
                2,
                TaskRow.MAIN_DISPLAY,
                listOf(target, other),
                userId = user,
                basePackage = other,
                realActivity = "$other/.Main",
            )
        assertEquals(
            listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE),
            placements(elsewhere),
        )
        assertEquals(LaunchGate.ColdStart.KEEP_PROCESS, coldStart(elsewhere))
    }

    @Test
    fun aCutReadCountsAsATaskElsewhere() {
        assertEquals(
            listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE),
            placements(cut = true),
        )
    }

    @Test
    fun aTaskOfThisDisplayStartedWithTheActivityIsReusedWhateverIsElsewhere() {
        val expected = listOf(LaunchGate.Placement.AS_IS, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.AS_IS)
        assertEquals("and one elsewhere", expected, placements(rooted(agent), rooted(TaskRow.MAIN_DISPLAY)))
        assertEquals("and a cut read", expected, placements(rooted(agent), cut = true))
    }

    @Test
    fun aTaskOfThisDisplayStartedWithAnotherActivityOrUnknownIsNotItsOwn() {
        val expected = listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE)
        assertEquals("another activity", expected, placements(rooted(agent, "$target/.Other"), rooted(0)))
        assertEquals("unknown", expected, placements(rooted(agent, realActivity = null), rooted(0)))
    }

    @Test
    fun aTaskOfThisDisplayStartedWithAnotherActivityOfTheAppIsNotATaskElsewhere() {
        assertEquals(
            listOf(LaunchGate.Placement.AS_IS, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.AS_IS),
            placements(rooted(agent, "$target/.Other")),
        )
    }

    @Test
    fun aTaskOfThisDisplayStartedAsADocumentOrByAnUnreportedIntentIsNotItsOwn() {
        val expected = listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE)
        assertEquals("a document", expected, placements(rooted(agent, document = true), rooted(0)))
        assertEquals("unreported", expected, placements(rooted(agent, document = null), rooted(0)))
        assertEquals(
            "a document, with nothing elsewhere",
            listOf(LaunchGate.Placement.AS_IS, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.AS_IS),
            placements(rooted(agent, document = true)),
        )
    }

    @Test
    fun anotherUsersCopyIsNeitherOwnNorElsewhere() {
        assertEquals(
            "another user's task elsewhere",
            listOf(LaunchGate.Placement.AS_IS, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.AS_IS),
            placements(rooted(TaskRow.MAIN_DISPLAY, userId = 10)),
        )
        assertEquals(
            "another user's task on this display, with the app's task elsewhere",
            listOf(LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.NEW_TASK, LaunchGate.Placement.REFUSE),
            placements(rooted(agent, userId = 10), rooted(TaskRow.MAIN_DISPLAY)),
        )
    }
}

class TaskOwnershipTest {
    private val agent = 7
    private val agentDisplays = setOf(agent)
    private val ownership = TaskOwnership()

    private fun task(
        taskId: Int,
        displayId: Int,
    ) = TaskRow(taskId, displayId, listOf("com.example.shop"))

    @Test
    fun aTaskOnAnAgentDisplayMayMoveToTheMainScreen() {
        val tasks = listOf(task(1, agent))
        assertNull(ownership.refuse(1, TaskRow.MAIN_DISPLAY, tasks, agentDisplays))
    }

    @Test
    fun aTaskWeStartedMayComeBackFromTheMainScreen() {
        ownership.remember(1)
        val tasks = listOf(task(1, TaskRow.MAIN_DISPLAY))
        assertNull(ownership.refuse(1, agent, tasks, agentDisplays))
    }

    @Test
    fun theUsersOwnTaskIsNeverPulledIntoTheBackground() {
        val tasks = listOf(task(2, TaskRow.MAIN_DISPLAY))
        val reason = ownership.refuse(2, agent, tasks, agentDisplays)
        assertTrue(reason.orEmpty(), reason.orEmpty().contains("neither started by the agent"))
    }

    @Test
    fun aTaskThatSpilledOntoTheMainScreenMayBeMovedBack() {
        // The agent drove an app that opened another app from the background.
        val tasks = listOf(task(5, TaskRow.MAIN_DISPLAY))
        assertNull(ownership.refuse(5, agent, tasks, agentDisplays, spilled = setOf(5)))
        assertTrue(
            "without the arrival it stays the user's task",
            ownership.refuse(5, agent, tasks, agentDisplays, spilled = setOf(9)) != null,
        )
    }

    @Test
    fun aTaskCannotMoveToSomebodyElsesDisplay() {
        ownership.remember(1)
        val tasks = listOf(task(1, agent))
        val reason = ownership.refuse(1, 99, tasks, agentDisplays)
        assertTrue(reason.orEmpty(), reason.orEmpty().contains("neither the main screen"))
    }

    @Test
    fun aTaskThatIsGoneCannotMove() {
        ownership.remember(1)
        val reason = ownership.refuse(1, agent, emptyList(), agentDisplays)
        assertTrue(reason.orEmpty(), reason.orEmpty().contains("does not exist"))
    }

    @Test
    fun releaseForgetsOwnership() {
        ownership.remember(1)
        assertTrue(ownership.owns(1))
        assertEquals("how many were forgotten", 1, ownership.clear())
        assertFalse(ownership.owns(1))
        val tasks = listOf(task(1, TaskRow.MAIN_DISPLAY))
        assertTrue(ownership.refuse(1, agent, tasks, agentDisplays).orEmpty().contains("neither started"))
    }

    @Test
    fun anInvalidTaskIdIsNeverOwned() {
        ownership.remember(-1)
        assertFalse(ownership.owns(-1))
    }
}
