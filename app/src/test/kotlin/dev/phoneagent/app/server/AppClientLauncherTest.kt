package dev.phoneagent.app.server

import android.content.Context
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.app.task.ComputerSession
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskSession
import dev.phoneagent.app.task.TaskSlot
import dev.phoneagent.app.task.call
import dev.phoneagent.app.task.productConfig
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.assembly.assembleClient
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The computer's tasks, opened with the app's parts once they have the phone's task slot. */
@RunWith(AndroidJUnit4::class)
class AppClientLauncherTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sessions get() = File(context.filesDir, "sessions")
    private val claimed = mutableListOf<Pair<TaskId, TaskSession>>()
    private var free = true

    /** Thrown by the claim once it took the slot, as the claim's caller is cancelled. */
    private var cutShort: CancellationException? = null
    private var refuse = false
    private val withdrawn = mutableListOf<TaskId>()
    private val slot =
        object : TaskSlot {
            override suspend fun claimForClient(
                task: TaskId,
                shown: TaskSession,
            ): Boolean =
                free.also {
                    if (it) claimed += task to shown
                    cutShort?.let { cancelled -> throw cancelled }
                }

            override fun withdraw(task: TaskId) {
                withdrawn += task
            }
        }
    private val client = ClientConfig(maxSteps = 30, waitForUserMs = 90_000, vision = false)

    private fun launcher(level: SecurityLevel = SecurityLevel.STANDARD) =
        AppClientLauncher(context, client, slot, { refuse }, level)

    private fun launch(launcher: AppClientLauncher = launcher()): ClientLaunch? =
        runBlocking { launcher.launch(FakeChatModel()) }

    /**
     * What the computer's assembly is built with, not only what `productConfig` gives: a call site
     * that changed the owners on the way would judge the phone's screens with names core's tests do
     * not take.
     */
    @Test
    fun theComputersAssemblyIsBuiltWithTheAppsOwnPackagesAndLabelsAsCoreTestsTakeThem() {
        val given = mutableListOf<ProductConfig>()
        AppClientLauncher(context, client, slot, { refuse }, assembler = { config ->
            given += config
            assembleClient(config)
        })
        assertEquals(listOf(PRODUCT_OWN_PACKAGES), given.map { it.ownPackages })
        assertEquals(listOf(PRODUCT_OWN_LABELS), given.map { it.ownLabels })
    }

    @Test
    fun aTaskThatCannotTakeTheSlotIsNotOpened() {
        free = false
        assertNull(launch())
        assertTrue(claimed.isEmpty())
        assertTrue(!sessions.exists() || sessions.list().isNullOrEmpty())
    }

    @Test
    fun aTaskThatDoesNotOpenGivesTheSlotItTookBack() {
        val launcher = launcher()
        val launch = launch(launcher)!!
        assertTrue("nothing given back while it opens", withdrawn.isEmpty())
        launcher.withdraw(launch)
        assertEquals(listOf(launch.setup.taskId), withdrawn)
    }

    @Test
    fun aClaimCutShortAsItsCallerIsCancelledGivesTheSlotBack() {
        cutShort = CancellationException("test: the call was given up")
        assertThrows(CancellationException::class.java) { launch() }
        val (task, _) = claimed.single()
        assertEquals(listOf(task), withdrawn)
    }

    @Test
    fun aRefusedClaimGivesNothingBack() {
        free = false
        assertNull(launch())
        assertTrue(withdrawn.isEmpty())
    }

    @Test
    fun theSlotIsTakenForTheTaskThatOpensShowingItsLogAndCards() =
        runBlocking {
            val launch = launch()!!
            val (task, shown) = claimed.single()
            assertEquals(launch.setup.taskId, task)
            assertTrue(shown is ComputerSession)

            val job = SupervisorJob()
            val runtime = AgentLoop.start(launch.setup, launch.sessionId, launch.settings, CoroutineScope(job))
            assertEquals(
                launch.settings,
                shown
                    .log()
                    .records
                    .first()
                    .event,
            )
            val tap = call("call-1", "phone_tap", "screen" to "s1", "ref" to "e2")
            assertNotNull("a listed tool has its card", shown.cards.card(tap, null, started = false))
            assertNull(
                "an unlisted one has none",
                shown.cards.card(call("call-2", "ask_user", "q" to "?"), null, started = false),
            )
            assertThrows(IllegalStateException::class.java) { runBlocking { shown.resume(CoroutineScope(job)) } }
            runtime.stop(StopCause.SHUTDOWN)
            runtime.phase.first { it is Phase.Stopped }
            job.cancelAndJoin()
        }

    @Test
    fun theTaskIsTheComputersAssemblyOverTheAppsConfiguration() {
        val model = FakeChatModel()
        val launch = runBlocking { launcher().launch(model) }!!
        val expected = assembleClient(productConfig(context))
        assertSame(model, launch.setup.plan.model)
        assertEquals(
            expected.listed,
            launch.setup.registry.tools
                .map(McpTool::of),
        )
        assertEquals(expected.listed, launcher().assembly.listed)
        assertEquals(expected.instructions, launcher().assembly.instructions)
        assertEquals(client.loopConfig(LoopConfig()), launch.setup.config)
        assertEquals(assemble(model, productConfig(context)).policyRules, launch.setup.rules)
    }

    @Test
    fun eachTaskHasASessionOfItsOwnAmongTheAppsSessions() {
        val first = launch()!!
        val second = launch()!!
        assertNotEquals(first.sessionId, second.sessionId)
        assertNotEquals(first.setup.taskId, second.setup.taskId)
        for (launch in listOf(first, second)) {
            assertEquals(StoragePath(launch.sessionId.value), launch.setup.files.dir)
            val probe = StoragePath("${launch.sessionId.value}/probe")
            runBlocking {
                launch.setup.files.storage
                    .writeAtomically(probe, byteArrayOf(1))
            }
            assertTrue(File(sessions, "${launch.sessionId.value}/probe").isFile)
        }
    }

    @Test
    fun theTaskDrivesTheMainDisplay() {
        val setup = launch()!!.setup
        assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), setup.screen?.surface)
        assertNull(setup.surfaces)
        assertTrue(setup.apps != null)
    }

    /** Why a snapshot of [screen] failed. */
    private suspend fun refusal(screen: ScreenPort): String? =
        try {
            screen.snapshot()
            null
        } catch (unavailable: ScreenUnavailableException) {
            unavailable.message
        }

    @Test
    fun theTasksScreenCallsHoldTheMainDisplaysLeaseOfTheProcess() =
        runBlocking {
            val screen = checkNotNull(launch()!!.setup.screen)
            assertEquals("the call reaches the port", "the accessibility service is not connected", refusal(screen))
            assertTrue(SurfaceLeases.PROCESS.take(Display.DEFAULT_DISPLAY))
            try {
                assertEquals("display 0 is in use by another call", refusal(screen))
                assertFalse(
                    "a refused call does not give the holder's lease back",
                    SurfaceLeases.PROCESS.take(Display.DEFAULT_DISPLAY),
                )
            } finally {
                SurfaceLeases.PROCESS.give(Display.DEFAULT_DISPLAY)
            }
        }

    @Test
    fun theTaskShownHoldsNoDisplayAndHasNoneToLose() =
        runBlocking {
            launch()!!
            val shown = claimed.single().second
            assertEquals(SurfacePlan.Main(reason = null), shown.plan)
            assertTrue("never lost", shown.lost.toList().isEmpty())
            shown.close()
        }

    @Test
    fun closingTheTaskShownClosesItsScreenPort() =
        runBlocking {
            val screen = checkNotNull(launch()!!.setup.screen)
            val port = (screen as LeasedScreen).port as AndroidScreen
            assertFalse(port.closed)

            claimed.single().second.close()

            assertTrue(port.closed)
        }

    @Test
    fun eachTaskStartsAtTheLevelAndAsTheConfirmationSettingSaysWhenItOpens() {
        val launcher = launcher(SecurityLevel.CAUTIOUS)
        assertEquals(TaskStarted(SecurityLevel.CAUTIOUS, unattended = false), launch(launcher)!!.settings)
        refuse = true
        assertEquals(TaskStarted(SecurityLevel.CAUTIOUS, unattended = true), launch(launcher)!!.settings)
        refuse = false
        assertEquals(TaskStarted(SecurityLevel.CAUTIOUS, unattended = false), launch(launcher)!!.settings)
    }
}
