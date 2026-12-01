@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffMoved
import dev.phoneagent.core.session.HandoffPlace
import dev.phoneagent.core.session.HandoffPlace.AGENT
import dev.phoneagent.core.session.HandoffPlace.UNKNOWN
import dev.phoneagent.core.session.HandoffPlace.USER
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

/**
 * `handoff/moved` records where the app of a handoff is (phase1 §7.3): USER once the hand-over
 * returned its ticket; UNKNOWN right before every take-back, so a stop or a crash during it leaves
 * UNKNOWN; after it only a place it made known (AGENT when it returned, USER when it threw the
 * port's ScreenUnavailableException), else the UNKNOWN stands; UNKNOWN for a hand-over that did not
 * settle. A hand-over that threw ScreenUnavailableException moved nothing and writes none. No record
 * repeats the one before it.
 */
class AgentLoopHandoffMovedTest {
    private val texts = LoopTexts()

    /** Hands over after [hand], takes back after [back]; either may take time or throw. */
    private class Surfaces(
        private val hand: suspend () -> Unit,
        private val back: suspend () -> Unit,
    ) : SurfaceManager {
        override val capability: StateFlow<SurfaceCapability> = MutableStateFlow(SurfaceCapability.Available(true))

        override suspend fun agentDisplay(task: TaskId): SurfaceAllocation =
            SurfaceAllocation.Ready(SurfaceRef(7, SurfaceKind.AGENT))

        override suspend fun release(task: TaskId) = Unit

        override suspend fun handToUser(
            task: TaskId,
            kind: HandoffKind,
        ): HandoffTicket {
            hand()
            return HandoffTicket(task, kind, SurfaceRef(7, SurfaceKind.AGENT), "t1")
        }

        override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef {
            back()
            return ticket.from
        }
    }

    /** How the handoff goes. */
    enum class Flow {
        /** The user answers at once; nothing cuts the call. */
        ANSWERED,

        /** Nobody answers; the tool's own 1 s timeout cuts the handoff off. */
        CUT,

        /** The user answers at once; the call's 5 s budget cuts the take-back off. */
        BUDGET,

        /** The user stops the task while it is handed over. */
        STOPPED,

        /** The user answers at once and stops the task 1 s later, while it is being taken back. */
        STOPPED_TAKING_BACK,
    }

    enum class Case(
        val flow: Flow,
        val hand: suspend () -> Unit,
        val back: suspend () -> Unit,
        val moved: List<HandoffPlace>,
    ) {
        TAKEN_BACK(Flow.ANSWERED, {}, {}, listOf(USER, UNKNOWN, AGENT)),
        TAKE_BACK_UNAVAILABLE(Flow.ANSWERED, {}, { throw unavailable() }, listOf(USER, UNKNOWN, USER)),
        TAKE_BACK_IO(Flow.ANSWERED, {}, { throw IOException("binder") }, listOf(USER, UNKNOWN)),
        TAKE_BACK_OWN_CANCELLATION(
            Flow.ANSWERED,
            {},
            { throw CancellationException("port scope") },
            listOf(USER, UNKNOWN),
        ),
        TAKE_BACK_ERROR(Flow.ANSWERED, {}, { throw NotImplementedError("port bug") }, listOf(USER, UNKNOWN)),
        HAND_OVER_UNAVAILABLE(Flow.ANSWERED, { throw unavailable() }, {}, emptyList()),
        HAND_OVER_IO(Flow.ANSWERED, { throw IOException("binder") }, {}, listOf(UNKNOWN)),
        HAND_OVER_ILLEGAL_STATE(Flow.ANSWERED, { throw IllegalStateException("port bug") }, {}, listOf(UNKNOWN)),
        HAND_OVER_ERROR(Flow.ANSWERED, { throw NotImplementedError("port bug") }, {}, listOf(UNKNOWN)),
        HAND_OVER_CUT(Flow.CUT, ::movedThenCut, {}, listOf(UNKNOWN)),
        CUT_TAKEN_BACK(Flow.CUT, {}, {}, listOf(USER, UNKNOWN, AGENT)),
        CUT_TAKE_BACK_UNAVAILABLE(Flow.CUT, {}, { throw unavailable() }, listOf(USER, UNKNOWN, USER)),
        CUT_TAKE_BACK_IO(Flow.CUT, {}, { throw IOException("binder") }, listOf(USER, UNKNOWN)),
        CUT_TAKE_BACK_HANGS(Flow.CUT, {}, { delay(60_000) }, listOf(USER, UNKNOWN)),
        CUT_TAKE_BACK_ERROR(Flow.CUT, {}, { throw NotImplementedError("port bug") }, listOf(USER, UNKNOWN)),
        TAKE_BACK_CUT_BY_BUDGET(Flow.BUDGET, {}, { delay(60_000) }, listOf(USER, UNKNOWN)),
        STOPPED_WHILE_HANDED_OVER(Flow.STOPPED, {}, {}, listOf(USER)),
        STOPPED_WHILE_TAKING_BACK(Flow.STOPPED_TAKING_BACK, {}, { delay(60_000) }, listOf(USER, UNKNOWN)),
    }

    /** Runs [case]'s handoff (c1, budget 5 s) to its end and returns the log. */
    private suspend fun TestScope.played(case: Case): List<SessionEvent> {
        val hand =
            FakeTool("hand", RiskClass.WRITE, timeoutMs = 5_000) { _, ctx ->
                if (case.flow == Flow.CUT) {
                    withTimeoutOrNull(1_000) { ctx.interaction.handOff(HandoffKind.LOGIN, "请登录") }
                } else {
                    ctx.interaction.handOff(HandoffKind.LOGIN, "请登录")
                }
                ToolResult.ok("接着做")
            }
        val harness =
            LoopHarness(
                this,
                FakeChatModel().calls(call("c1", "hand")).answers("好了"),
                tools = listOf(hand),
                surfaces = Surfaces(case.hand, case.back),
            )
        val loop = harness.start()
        backgroundScope.launch {
            loop.phase.collect { phase ->
                if (phase is Phase.Waiting && phase.reason == WaitReason.HANDOFF) {
                    when (case.flow) {
                        Flow.ANSWERED, Flow.BUDGET -> {
                            loop.answer(phase.promptId!!, UserReply.HandoffDone)
                        }

                        Flow.STOPPED -> {
                            loop.stop(StopCause.USER)
                        }

                        Flow.STOPPED_TAKING_BACK -> {
                            loop.answer(phase.promptId!!, UserReply.HandoffDone)
                            launch {
                                delay(1_000)
                                loop.stop(StopCause.USER)
                            }
                        }

                        Flow.CUT -> {
                            // Nobody answers: the tool's own timeout cuts the handoff off.
                        }
                    }
                }
            }
        }
        loop.followup(text("登录"))
        advanceUntilIdle()
        return harness.events()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Case::class)
    fun `each move records where it left the app`(case: Case) =
        runTest {
            val events = played(case)

            val prompt = events.only<HandoffStarted>().single().promptId
            val moved = events.only<HandoffMoved>()
            assertEquals(case.moved.map { HandoffMoved(prompt, it) }, moved, "$events")
            assertTrue(
                moved.zipWithNext().none { (before, after) ->
                    before == after
                },
                "a record repeats the one before it: $moved",
            )
        }

    @Test
    fun `the take-back's place comes before the handoff's end, and the log says UNKNOWN while the port takes back`() =
        runTest {
            var seenWhileTakingBack: List<SessionEvent> = emptyList()
            lateinit var harness: LoopHarness
            val surfaces = Surfaces(hand = {}, back = { seenWhileTakingBack = harness.events() })
            val hand =
                FakeTool("hand", RiskClass.WRITE) { _, ctx ->
                    ctx.interaction.handOff(HandoffKind.LOGIN, "请登录")
                    ToolResult.ok("接着做")
                }
            harness =
                LoopHarness(
                    this,
                    FakeChatModel().calls(call("c1", "hand")).answers("好了"),
                    listOf(hand),
                    surfaces = surfaces,
                )
            val loop = harness.start()
            loop.followup(text("登录"))
            val prompt = loop.awaitPrompt().promptId!!
            assertTrue(loop.answer(prompt, UserReply.HandoffDone))
            loop.awaitPhase(Phase.Done)

            // A stop or a crash while the port takes back leaves the log saying UNKNOWN, never USER.
            assertEquals(
                listOf(HandoffMoved(prompt, USER), HandoffMoved(prompt, UNKNOWN)),
                seenWhileTakingBack.only<HandoffMoved>(),
            )
            val events = harness.events()
            val start = events.indexOf(events.only<HandoffStarted>().single())
            assertEquals(
                listOf(
                    HandoffMoved(prompt, USER),
                    HandoffMoved(prompt, UNKNOWN),
                    HandoffMoved(prompt, AGENT),
                    HandoffEnded(prompt, HandoffResult.DONE),
                ),
                events.subList(start + 1, start + 5),
            )
        }

    @Test
    fun `a cut between the UNKNOWN before the take-back and the port's call ends as a failed take-back`() =
        runTest {
            // The cut (the tool's own 1 s) lands while the UNKNOWN is being written; the port then
            // sees a cancelled call and, as a real one does, gives up at once.
            var takenBack = 0
            val surfaces =
                Surfaces(hand = {}, back = {
                    takenBack++
                    currentCoroutineContext().ensureActive()
                })
            val hand = Hand { handOff -> withTimeoutOrNull(1_000) { handOff() } }
            val harness =
                LoopHarness(
                    this,
                    FakeChatModel().calls(call("c1", "hand")).answers("好了"),
                    listOf(hand.tool),
                    surfaces = surfaces,
                )
            val loop = harness.start()
            loop.followup(text("登录"))
            val prompt = loop.awaitPrompt().promptId!!
            assertTrue(loop.answer(prompt, UserReply.HandoffDone))
            // The next append is that UNKNOWN: it takes 2 s, to its end despite the cut.
            harness.storage.beforeAppend = {
                harness.storage.beforeAppend = {}
                delay(2_000)
            }
            advanceUntilIdle()

            val events = harness.events()
            assertEquals(
                listOf(HandoffMoved(prompt, USER), HandoffMoved(prompt, UNKNOWN)),
                events.only<HandoffMoved>(),
                "$events",
            )
            assertEquals(1, takenBack, "called once, on a cancelled call, and not again")
            val result = events.only<ToolResultRecorded>().single { it.callId == ToolCallId("c1") }.result
            assertEquals(ToolStatus.ERROR, result.status, "a failed take-back, not as if the app were back")
            assertEquals(
                "${texts.toolError}${ScreenUnavailableException::class.java.name}\n${texts.screenUnknown}",
                result.text(),
            )
            assertFalse(hand.wentOn, "the tool did not go on acting")
            assertTrue(events.only<HandoffEnded>().isEmpty())
        }

    @Test
    fun `the log ends with UNKNOWN while the port takes back after a cut`() =
        runTest {
            // The tool's own 1 s cuts the handoff off; the port then holds the take-back at a barrier.
            val entered = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val surfaces =
                Surfaces(hand = {}, back = {
                    entered.complete(Unit)
                    released.await()
                })
            val hand = Hand { handOff -> withTimeoutOrNull(1_000) { handOff() } }
            val harness =
                LoopHarness(
                    this,
                    FakeChatModel().calls(call("c1", "hand")).answers("好了"),
                    listOf(hand.tool),
                    surfaces = surfaces,
                )
            val loop = harness.start()
            loop.followup(text("登录"))
            val prompt = loop.awaitPrompt().promptId!!
            entered.await()

            // A stop or a crash now leaves the log saying UNKNOWN, never USER.
            val held = harness.events()
            assertEquals(listOf(HandoffMoved(prompt, USER), HandoffMoved(prompt, UNKNOWN)), held.only<HandoffMoved>())
            assertEquals(HandoffMoved(prompt, UNKNOWN), held.last(), "$held")

            released.complete(Unit)
            loop.awaitPhase(Phase.Done)
            assertEquals(
                listOf(HandoffMoved(prompt, USER), HandoffMoved(prompt, UNKNOWN), HandoffMoved(prompt, AGENT)),
                harness.events().only<HandoffMoved>(),
            )
            assertTrue(hand.wentOn, "taken back, the tool went on")
        }

    /** The hand tool: hands off through [cut], then sets [wentOn]. */
    private class Hand(
        cut: suspend (suspend () -> Unit) -> Unit,
    ) {
        var wentOn = false
        val tool =
            FakeTool("hand", RiskClass.WRITE) { _, ctx ->
                cut { ctx.interaction.handOff(HandoffKind.LOGIN, "请登录") }
                wentOn = true
                ToolResult.ok("接着做")
            }
    }

    @Test
    fun `control - main-display mode and an unattended task write none`() =
        runTest {
            for (unattended in listOf(false, true)) {
                val hand =
                    FakeTool("hand", RiskClass.WRITE) { _, ctx ->
                        ctx.interaction.handOff(HandoffKind.LOGIN, "请登录")
                        ToolResult.ok("接着做")
                    }
                val harness =
                    LoopHarness(
                        this,
                        FakeChatModel().calls(call("c1", "hand")).answers("好了"),
                        listOf(hand),
                        surfaces = Surfaces(hand = {}, back = {}).takeIf { unattended },
                        settings = if (unattended) LoopHarness.UNATTENDED else LoopHarness.ATTENDED,
                    )
                val loop = harness.start()
                loop.followup(text("登录"))
                if (!unattended) assertTrue(loop.answer(loop.awaitPrompt().promptId!!, UserReply.HandoffDone))
                loop.awaitPhase(Phase.Done)

                assertEquals(1, harness.events().only<HandoffEnded>().size, "unattended=$unattended")
                assertEquals(emptyList<HandoffMoved>(), harness.events().only<HandoffMoved>(), "unattended=$unattended")
            }
        }
}

private fun unavailable(): ScreenUnavailableException = ScreenUnavailableException("display 7 gone")

/** Moves the app despite a cut, then lets the cut through: the ticket is lost. */
private suspend fun movedThenCut() {
    withContext(NonCancellable) { delay(2_000) }
    currentCoroutineContext().ensureActive()
}
