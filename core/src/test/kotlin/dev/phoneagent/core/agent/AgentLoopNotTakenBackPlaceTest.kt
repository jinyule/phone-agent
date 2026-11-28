@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.PolicySamples.handOff
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffMoved
import dev.phoneagent.core.session.HandoffPlace
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.deriveMessages
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

/**
 * A take-back that failed after the user's turn (NOT_TAKEN_BACK) says where the app is, as a text
 * of its own after the result's own, by the prompt's last `handoff/moved` (phase1 §7.3): USER
 * after the port's ScreenUnavailableException, UNKNOWN after any other IOException. Both the call
 * that handed off itself (hand_to_user) and the policy's hand-off (the Gate) get it, and it is
 * part of the recorded result, so the model sees it once however often the log is read.
 */
class AgentLoopNotTakenBackPlaceTest {
    private val c1 = ToolCallId("c1")
    private val texts = LoopTexts()
    private val handToUser = PhaseOneTools.create(ScreenFormatter()).single { it.def.name == "hand_to_user" }

    /** How the take-back after the user's turn ends, and what the result then says about the app. */
    enum class Place(
        val back: () -> Unit,
        val last: HandoffPlace,
        val note: (LoopTexts) -> String,
    ) {
        USER({ throw ScreenUnavailableException("display 7 gone") }, HandoffPlace.USER, LoopTexts::leftWithUser),
        UNKNOWN({ throw IOException("binder") }, HandoffPlace.UNKNOWN, LoopTexts::placeUnknown),
    }

    /** Hands over at once; [takeBack] runs before the take-back returns, and may throw. */
    private class Surfaces(
        private val takeBack: () -> Unit,
    ) : SurfaceManager {
        override val capability: StateFlow<SurfaceCapability> = MutableStateFlow(SurfaceCapability.Available(true))

        override suspend fun agentDisplay(task: TaskId): SurfaceAllocation =
            SurfaceAllocation.Ready(SurfaceRef(7, SurfaceKind.AGENT))

        override suspend fun release(task: TaskId) = Unit

        override suspend fun handToUser(
            task: TaskId,
            kind: HandoffKind,
        ): HandoffTicket = HandoffTicket(task, kind, SurfaceRef(7, SurfaceKind.AGENT), "t1")

        override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef {
            takeBack()
            return ticket.from
        }
    }

    /** How c1 hands off: hand_to_user itself, or a `send` the policy hands off. */
    private enum class Path { TOOL, GATE }

    /**
     * Runs c1 on [path] over [surfaces], on [storage]; the user answers DONE. A screen is read
     * after the handoff, so no screen note follows.
     */
    private fun TestScope.harness(
        path: Path,
        surfaces: Surfaces,
        storage: InMemoryStoragePort = InMemoryStoragePort(),
        model: FakeChatModel = FakeChatModel(),
        screen: ScriptedScreen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"), ScriptedScreen.snapshotOf("s2")),
    ): LoopHarness {
        val tool: Tool =
            when (path) {
                Path.TOOL -> handToUser
                Path.GATE -> FakeTool("send", RiskClass.OUTWARD)
            }
        return LoopHarness(
            this,
            model,
            tools = listOf(tool),
            policy = if (path == Path.GATE) ScriptedPolicy(handOff) else ScriptedPolicy(),
            screen = screen,
            surfaces = surfaces,
            storage = storage,
        )
    }

    private fun model(path: Path): FakeChatModel =
        when (path) {
            Path.TOOL -> FakeChatModel().calls(call("c1", "hand_to_user", """{"kind":"login","reason":"请登录"}"""))
            Path.GATE -> FakeChatModel().calls(call("c1", "send"))
        }.answers("好了")

    private suspend fun TestScope.played(
        path: Path,
        surfaces: Surfaces,
        screen: ScriptedScreen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"), ScriptedScreen.snapshotOf("s2")),
    ): LoopHarness {
        val harness = harness(path, surfaces, model = model(path), screen = screen)
        val loop = harness.start()
        loop.followup(text("登录"))
        loop.answer(loop.awaitPrompt().promptId!!, UserReply.HandoffDone)
        advanceUntilIdle()
        return harness
    }

    private suspend fun LoopHarness.resultOf(id: ToolCallId): ToolResult =
        events().only<ToolResultRecorded>().single { it.callId == id }.result

    /** The result's texts, one per part: the tool's own, then each note the loop added after it. */
    private fun ToolResult.textParts(): List<String> = content.map { (it as Part.Text).text }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Place::class)
    fun `hand_to_user's own result says where the app is`(place: Place) =
        runTest {
            val harness = played(Path.TOOL, Surfaces(place.back))

            val events = harness.events()
            assertEquals(HandoffResult.NOT_TAKEN_BACK, events.only<HandoffEnded>().single().result)
            assertEquals(place.last, events.only<HandoffMoved>().last().to)
            val result = harness.resultOf(c1)
            assertEquals(ToolStatus.ERROR, result.status)
            assertEquals(listOf(TOOL_NOT_TAKEN_BACK, place.note(texts)), result.textParts())
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Place::class)
    fun `the policy's hand-off says where the app is`(place: Place) =
        runTest {
            val harness = played(Path.GATE, Surfaces(place.back))

            val events = harness.events()
            assertEquals(HandoffResult.NOT_TAKEN_BACK, events.only<HandoffEnded>().single().result)
            assertEquals(place.last, events.only<HandoffMoved>().last().to)
            val result = harness.resultOf(c1)
            assertEquals(ToolStatus.REFUSED, result.status)
            assertEquals(listOf(texts.handoffFailed, place.note(texts)), result.textParts())
        }

    @Test
    fun `where the app is comes before the screen note when no screen can be read after the take-back`() =
        runTest {
            val parts =
                Path.entries.associateWith { path ->
                    val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"))
                    val surfaces =
                        Surfaces {
                            screen.unavailable = "display 7 gone"
                            throw ScreenUnavailableException("display 7 gone")
                        }
                    played(path, surfaces, screen).resultOf(c1).textParts()
                }

            assertEquals(
                mapOf(
                    Path.TOOL to listOf(TOOL_NOT_TAKEN_BACK, texts.leftWithUser, texts.screenUnknown),
                    Path.GATE to listOf(texts.handoffFailed, texts.leftWithUser, texts.screenUnknown),
                ),
                parts,
            )
        }

    @Test
    fun `control - a handoff taken back says nothing about where the app is`() =
        runTest {
            for (path in Path.entries) {
                val result = played(path, Surfaces {}).resultOf(c1).textParts().joinToString("\n")
                assertFalse(texts.leftWithUser in result, "$path: $result")
                assertFalse(texts.placeUnknown in result, "$path: $result")
            }
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Place::class)
    fun `the note is read from the log once, however often the log is read and after a resume`(place: Place) =
        runTest {
            val first = played(Path.TOOL, Surfaces(place.back))
            val note = place.note(texts)
            assertEquals(1, deriveMessages(first.records()).toString().occurrences(note), "first read")
            assertEquals(1, deriveMessages(first.records()).toString().occurrences(note), "second read")

            // The process ends while the task waits for input; a new runtime takes the log over.
            val ended = InMemoryStoragePort()
            first.storage.files.forEach { (path, bytes) -> ended.files[path] = bytes.copyOf() }
            val model = FakeChatModel().answers("知道了")
            val second = harness(Path.TOOL, Surfaces(place.back), ended, model)
            val resumed = second.resume()
            resumed.followup(text("现在呢"))
            advanceUntilIdle()
            assertEquals(1, deriveMessages(second.records()).toString().occurrences(note), "after the resume")
            assertEquals(
                1,
                model.requests
                    .single()
                    .toString()
                    .occurrences(note),
                "in the resumed task's request",
            )
        }

    private fun String.occurrences(part: String): Int = split(part).size - 1

    private companion object {
        /** hand_to_user's own result for NOT_TAKEN_BACK, before the runtime's note. */
        const val TOOL_NOT_TAKEN_BACK =
            "切换屏幕失败：用户处理完以后没能把 App 收回来，不知道用户做了什么。先 phone_observe 看看现在的画面，再决定。"
    }
}
