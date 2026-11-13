@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.TaskId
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
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionWriteException
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CancellationException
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

/**
 * `handoff/moved` records where each move of a handoff left the app (phase1 §7.3): USER when the
 * hand-over returned its ticket or the take-back threw the port's ScreenUnavailableException,
 * AGENT only when a take-back returned, UNKNOWN when a move ended any other way. A hand-over that
 * threw ScreenUnavailableException moved nothing and writes none; a stop while handed over writes
 * nothing more.
 */
class AgentLoopHandoffMovedTest {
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
    }

    enum class Case(
        val flow: Flow,
        val hand: suspend () -> Unit,
        val back: suspend () -> Unit,
        val moved: List<HandoffPlace>,
    ) {
        TAKEN_BACK(Flow.ANSWERED, {}, {}, listOf(HandoffPlace.USER, HandoffPlace.AGENT)),
        TAKE_BACK_UNAVAILABLE(Flow.ANSWERED, {}, { throw unavailable() }, listOf(HandoffPlace.USER, HandoffPlace.USER)),
        TAKE_BACK_IO(
            Flow.ANSWERED,
            {},
            { throw IOException("binder") },
            listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN),
        ),
        TAKE_BACK_OWN_CANCELLATION(
            Flow.ANSWERED,
            {},
            { throw CancellationException("port scope cancelled") },
            listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN),
        ),
        TAKE_BACK_ERROR(Flow.ANSWERED, {
        }, { throw NotImplementedError("port bug") }, listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN)),
        HAND_OVER_UNAVAILABLE(Flow.ANSWERED, { throw unavailable() }, {}, emptyList()),
        HAND_OVER_IO(Flow.ANSWERED, { throw IOException("binder") }, {}, listOf(HandoffPlace.UNKNOWN)),
        HAND_OVER_ILLEGAL_STATE(
            Flow.ANSWERED,
            { throw IllegalStateException("port bug") },
            {},
            listOf(HandoffPlace.UNKNOWN),
        ),
        HAND_OVER_ERROR(Flow.ANSWERED, { throw NotImplementedError("port bug") }, {}, listOf(HandoffPlace.UNKNOWN)),
        HAND_OVER_CUT(Flow.CUT, ::movedThenCut, {}, listOf(HandoffPlace.UNKNOWN)),
        CUT_TAKEN_BACK(Flow.CUT, {}, {}, listOf(HandoffPlace.USER, HandoffPlace.AGENT)),
        CUT_TAKE_BACK_UNAVAILABLE(Flow.CUT, {}, { throw unavailable() }, listOf(HandoffPlace.USER, HandoffPlace.USER)),
        CUT_TAKE_BACK_IO(
            Flow.CUT,
            {},
            { throw IOException("binder") },
            listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN),
        ),
        CUT_TAKE_BACK_HANGS(Flow.CUT, {}, { delay(60_000) }, listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN)),
        CUT_TAKE_BACK_ERROR(Flow.CUT, {
        }, { throw NotImplementedError("port bug") }, listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN)),
        TAKE_BACK_CUT_BY_BUDGET(Flow.BUDGET, {}, { delay(60_000) }, listOf(HandoffPlace.USER, HandoffPlace.UNKNOWN)),
        STOPPED_WHILE_HANDED_OVER(Flow.STOPPED, {}, {}, listOf(HandoffPlace.USER)),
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
                        Flow.ANSWERED, Flow.BUDGET -> loop.answer(phase.promptId!!, UserReply.HandoffDone)
                        Flow.STOPPED -> loop.stop(StopCause.USER)
                        Flow.CUT -> Unit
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
            assertEquals(case.moved.map { HandoffMoved(prompt, it) }, events.only<HandoffMoved>(), "$events")
        }

    @Test
    fun `the take-back's place comes before the handoff's end, and the log says USER while the port takes back`() =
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

            assertEquals(listOf(HandoffMoved(prompt, HandoffPlace.USER)), seenWhileTakingBack.only<HandoffMoved>())
            val events = harness.events()
            val start = events.indexOf(events.only<HandoffStarted>().single())
            assertEquals(
                listOf(
                    HandoffMoved(prompt, HandoffPlace.USER),
                    HandoffMoved(prompt, HandoffPlace.AGENT),
                    HandoffEnded(prompt, HandoffResult.DONE),
                ),
                events.subList(start + 1, start + 4),
            )
        }

    @Test
    fun `a log that fails while an Error comes out of the take-back leaves the Error as it is`() =
        runTest {
            val bug = NotImplementedError("port bug")
            lateinit var harness: LoopHarness
            val surfaces =
                Surfaces(hand = {}, back = {
                    harness.storage.failAppend = true
                    throw bug
                })
            val hand =
                FakeTool("hand", RiskClass.WRITE) { _, ctx ->
                    withTimeoutOrNull(1_000) { ctx.interaction.handOff(HandoffKind.LOGIN, "请登录") }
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
            advanceUntilIdle()

            val escaped = harness.uncaught.single()
            assertTrue(generateSequence(escaped) { it.cause }.any { it === bug }, "not replaced: $escaped")
            assertEquals(
                listOf(ScreenUnavailableException::class.java, SessionWriteException::class.java),
                bug.suppressed.map { it.javaClass },
            )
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
