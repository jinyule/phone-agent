package dev.phoneagent.app.task

import android.util.Size
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class HandoffScreenLeaseTest {
    @Test(timeout = TEST_MS)
    fun aResumedTaskGetsTheStandardUnavailableResultUntilTheOldMoveReturns() =
        withDisplay { fixture ->
            val model =
                FakeChatModel()
                    .calls(call("hand", "hand_to_user", """{"kind":"login","reason":"Log in"}"""))
                    .calls(call("read", "phone_observe", """{"image":false,"reason":"Read the screen"}"""))
                    .answers("The screen is busy")
            val session = fixture.session(model)
            val windows = AtomicInteger()
            fixture.host.onWindows = { windows.incrementAndGet() }
            fixture.helper.onCall = { call ->
                if (call == "moveTask $ANDROID_TASK 0") fixture.block()
            }
            val settings = TaskStarted(SecurityLevel.STANDARD, unattended = false)
            val old = session.start(SessionId("handoff"), settings, fixture.scope)
            old.followup(input)
            fixture.awaitEntry()
            old.stop(StopCause.USER)
            assertEquals(
                Phase.Stopped(StopCause.USER),
                withTimeoutOrNull(CALL_MS) {
                    old.phase.first { it is Phase.Stopped }
                },
            )
            assertFalse(
                "the move is still in flight at the stop deadline",
                session.log().records.any { it.event is TaskStopped },
            )

            val readsBeforeResume = windows.get()
            val resumed = session.resume(fixture.scope)
            resumed.followup(input)
            assertEquals(Phase.Done, withTimeoutOrNull(CALL_MS) { resumed.phase.first { it == Phase.Done } })
            assertEquals("the resumed observe reached no device read", readsBeforeResume, windows.get())
            val recorded =
                session
                    .log()
                    .records
                    .map { it.event }
                    .filterIsInstance<ToolResultRecorded>()
                    .single { it.callId == ToolCallId("read") }
            assertEquals(ToolStatus.ERROR, recorded.result.status)
            val visible =
                model.requests
                    .last()
                    .messages
                    .flatMap { it.parts }
                    .filterIsInstance<Part.ToolResult>()
                    .single { it.id == recorded.callId }
            assertEquals(recorded.result.toPart(recorded.callId), visible)
            val text =
                visible.parts
                    .filterIsInstance<Part.Text>()
                    .single()
                    .text
            assertTrue(session.setup.config.texts.reasonWithheld in text)
            assertOtherTaskCanRead(fixture)
            fixture.answer.countDown()
            assertScreenBecomesAvailable(checkNotNull(session.setup.screen))
        }

    private suspend fun assertOtherTaskCanRead(fixture: Fixture) {
        val plan =
            withTimeout(CALL_MS) {
                DisplayPlanner(fixture.plan.surfaces).plan(TaskId("another-task"))
            } as SurfacePlan.Agent
        fixture.host.sizes = fixture.host.sizes + (plan.held.displayId to Size(100, 100))
        val screen = checkNotNull(fixture.session(CapabilitiesOnly, plan).setup.screen)
        assertEquals(
            "the other task can check for changes",
            false,
            withTimeoutOrNull(CALL_MS) { screen.awaitChange(0) },
        )
        plan.release()
    }

    private suspend fun assertScreenBecomesAvailable(screen: ScreenPort) {
        val available =
            withTimeoutOrNull(CALL_MS) {
                while (moveRefused { screen.awaitChange(0) } != false) yield()
                true
            }
        assertEquals("the same screen becomes available after the old move returns", true, available)
    }

    @Test(timeout = TEST_MS)
    fun aScreenPortCallInFlightRefusesHandOutBeforeTheHelperMovesAnApp() =
        withDisplay { fixture ->
            val session = fixture.session(CapabilitiesOnly)
            fixture.host.onWindows = fixture::block
            val screen = checkNotNull(session.setup.screen)
            val reading = fixture.scope.async { screen.awaitChange(0) }
            fixture.awaitEntry()

            val refused = moveRefused { fixture.plan.surfaces.handToUser(task, HandoffKind.LOGIN) }
            assertEquals("hand-out cannot proceed while this task is reading", true, refused)
            assertFalse("the helper is not even asked", fixture.helper.calls.any { it.startsWith("taskOnTop ") })
            assertFalse(fixture.helper.calls.any { it.startsWith("moveTask ") })

            fixture.answer.countDown()
            withTimeout(CALL_MS) { reading.await() }
            assertNotNull(withTimeoutOrNull(CALL_MS) { fixture.plan.surfaces.handToUser(task, HandoffKind.LOGIN) })
        }

    @Test(timeout = TEST_MS)
    fun aBlockedTakeBackRefusesTheSameTasksScreenCallsUntilItReturns() =
        withDisplay { fixture ->
            val session = fixture.session(CapabilitiesOnly)
            val surfaces = fixture.plan.surfaces
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            val windows = AtomicInteger()
            fixture.host.onWindows = { windows.incrementAndGet() }
            fixture.helper.onCall = { call ->
                if (call == "moveTask $ANDROID_TASK ${fixture.plan.held.displayId}") fixture.block()
            }
            val taking = fixture.scope.async { surfaces.takeBack(ticket) }
            fixture.awaitEntry()

            val screen = checkNotNull(session.setup.screen)
            val refused = moveRefused { screen.awaitChange(0) }
            assertEquals("the task's screen calls are refused while its app is taken back", true, refused)
            assertEquals("no device read while the take-back is blocked", 0, windows.get())

            fixture.answer.countDown()
            assertEquals(fixture.plan.held.ref, withTimeout(CALL_MS) { taking.await() })
            assertScreenBecomesAvailable(screen)
        }

    @Test(timeout = TEST_MS)
    fun aScreenPortCallInFlightRefusesTakeBackAndClosesTheHandoffAfterItReturns() =
        withDisplay { fixture ->
            val session = fixture.session(CapabilitiesOnly)
            val surfaces = fixture.plan.surfaces
            fixture.helper.packagesOf[ANDROID_TASK] = listOf("com.mail")
            surfaces.started(task, "com.mail")
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            fixture.host.onWindows = fixture::block
            val screen = checkNotNull(session.setup.screen)
            val reading = fixture.scope.async { screen.awaitChange(0) }
            fixture.awaitEntry()

            val refused = moveRefused { surfaces.takeBack(ticket) }
            assertEquals("take-back cannot proceed while this task is reading", true, refused)
            assertFalse(fixture.helper.calls.any { it == "moveTask $ANDROID_TASK ${fixture.plan.held.displayId}" })

            fixture.answer.countDown()
            withTimeout(CALL_MS) { reading.await() }
            // Closing rechecks the display's tasks before forgetting the packages left with the user.
            assertEquals("the close gives the task lease back", true, closed(fixture))
            assertEquals(null, fixture.plan.held.handed)
            assertEquals(ANDROID_TASK, fixture.helper.top[0])
            assertEquals("the app the user keeps is forgotten", emptyList<String>(), fixture.plan.held.mutes())
        }

    @Test(timeout = TEST_MS)
    fun closingTheTaskWhileARefusedTakeBackWaitsToCloseReleasesItsDisplayAfterTheClose() =
        withDisplay { fixture ->
            val session = fixture.session(CapabilitiesOnly)
            val surfaces = fixture.plan.surfaces
            val displayId = fixture.plan.held.displayId
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            fixture.host.onWindows = fixture::block
            val screen = checkNotNull(session.setup.screen)
            val reading = fixture.scope.async { screen.awaitChange(0) }
            fixture.awaitEntry()
            assertEquals(true, moveRefused { surfaces.takeBack(ticket) })

            assertEquals("closing the task returns", Unit, withTimeoutOrNull(CALL_MS) { fixture.plan.release() })
            assertFalse("not released before the handoff is closed", displayId in fixture.helper.released)
            fixture.answer.countDown()
            withTimeout(CALL_MS) { reading.await() }
            assertEquals("the close gives the task lease back", true, closed(fixture))
            assertTrue(displayId in fixture.helper.released)
            val asked = listOf("taskOnTop $displayId", "releaseDisplay $displayId")
            val calls = fixture.helper.calls.filter { it in asked }
            assertEquals(
                "the close asks the helper what the user keeps, then the display is released once",
                listOf("taskOnTop $displayId", "taskOnTop $displayId", "releaseDisplay $displayId"),
                calls,
            )
        }

    /**
     * Whether the task lease could be taken (and was given back) within [CALL_MS]: the close of a
     * refused take-back holds it from the screen call's return until its helper calls are done.
     */
    private suspend fun closed(fixture: Fixture): Boolean? =
        withTimeoutOrNull(CALL_MS) {
            val lease = fixture.plan.surfaces.taskLease(task)
            while (!lease.take()) yield()
            lease.give()
            true
        }

    private suspend fun moveRefused(call: suspend () -> Unit): Boolean? =
        withTimeoutOrNull(CALL_MS) {
            try {
                call()
                false
            } catch (busy: ScreenUnavailableException) {
                if (busy.message != "the task's screen is in use by another call") throw busy
                true
            }
        }

    private fun withDisplay(check: suspend (Fixture) -> Unit) =
        runBlocking {
            val io = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
            val work = Executors.newFixedThreadPool(WORK_THREADS).asCoroutineDispatcher()
            val scope = CoroutineScope(SupervisorJob() + io)
            val helper = FakeHelperCore()
            val host = FakeHost()
            // Connected before the displays look: they are never without a helper, which is a reason
            // for the main display.
            val source = FakeSource().also { it.helper = helper }
            val device = FakeDevice().apply { this.host = host }
            val answer = CountDownLatch(1)
            try {
                val surfaces = HelperSurfaces(source, device, scope, SurfaceConfig(maxDisplays = 2), io)
                val plan = withTimeout(SETUP_MS) { DisplayPlanner(surfaces, io).plan(task) } as SurfacePlan.Agent
                helper.top[plan.held.displayId] = ANDROID_TASK
                host.sizes = host.sizes + (plan.held.displayId to Size(100, 100))
                AgentAccessibility.attach(host)
                check(Fixture(scope, work, plan, helper, host, answer))
            } finally {
                answer.countDown()
                try {
                    withTimeout(CALL_MS) { scope.coroutineContext.job.cancelAndJoin() }
                } finally {
                    AgentAccessibility.detach(host)
                    work.close()
                    io.close()
                }
            }
        }

    private class Fixture(
        val scope: CoroutineScope,
        private val work: CoroutineDispatcher,
        val plan: SurfacePlan.Agent,
        val helper: FakeHelperCore,
        val host: FakeHost,
        val answer: CountDownLatch,
    ) {
        private val entered = CountDownLatch(1)

        fun block() {
            entered.countDown()
            answer.await(LATCH_S, TimeUnit.SECONDS)
        }

        fun awaitEntry() {
            assertTrue("the fake device has entered the blocked call", entered.await(LATCH_S, TimeUnit.SECONDS))
        }

        fun session(
            model: ChatModel,
            plan: SurfacePlan.Agent = this.plan,
        ): AppTaskSession {
            val config = ProductConfig(setOf("dev.phoneagent"), setOf("PhoneAgent"))
            val assembly = assemble(model, config)
            val parts =
                TaskDevice.of(
                    ApplicationProvider.getApplicationContext(),
                    plan,
                    plan.task,
                    assembly.analyzer,
                    config.tuning,
                )
            val files = SessionFiles(InMemoryStoragePort(), StoragePath("handoff"))
            val setup = assembly.setup(plan.task, files, parts.screen, parts.surfaces, parts.apps)
            return AppTaskSession(
                setup.copy(
                    config = setup.config.copy(stopDeadlineMs = STOP_MS),
                    policy = PolicyEngine { _, _, _ -> Verdict.Allow },
                ),
                work,
                plan,
            )
        }
    }

    private companion object {
        val task = TaskId("task")
        val input = UserInput(listOf(Part.Text("Continue")))
        const val ANDROID_TASK = 77
        const val WORK_THREADS = 4
        const val STOP_MS = 100L
        const val CALL_MS = 3_000L
        const val SETUP_MS = 10_000L
        const val LATCH_S = 15L
        const val TEST_MS = 60_000L
    }
}
