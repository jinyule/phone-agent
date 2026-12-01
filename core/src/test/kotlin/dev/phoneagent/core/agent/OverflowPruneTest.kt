package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.session.CompactionEnded
import dev.phoneagent.core.session.CompactionOutcome
import dev.phoneagent.core.session.CompactionPrune
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionSamples
import dev.phoneagent.core.session.SurfaceOp
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.TEST_WIRE
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [OverflowPrune]: one forced prune and an immediate retry per overflow, off the Anthropic path. */
class OverflowPruneTest {
    private val overflow = ModelError.ContextOverflow("prompt is too long")
    private val png = Part.Image(SessionSamples.blob, "image/png", 10, 20)

    /** A log of [events] at seq 1, 2, …, and what the interceptor appends to it. */
    private class Log(
        events: List<SessionEvent>,
    ) : StepLog {
        val records = events.mapIndexed { index, event -> SessionRecord(index + 1L, 0, event) }.toMutableList()
        val appended = mutableListOf<SessionEvent>()

        override val taskId = TaskId("t")

        override suspend fun records() = records.toList()

        override suspend fun appendRuntimeContext(parts: List<Part>) = error("unused")

        override suspend fun append(
            event: SessionEvent,
            surfaceOp: SurfaceOp,
            sources: List<Long>,
        ): SessionRecord {
            appended += event
            return SessionRecord(records.size + 1L, 0, event, surfaceOp).also { records += it }
        }
    }

    private fun header(protocol: ModelProtocol) =
        RequestHeader(
            provider = SessionSamples.provider,
            model = SessionSamples.model,
            protocol = protocol,
            wire = TEST_WIRE,
            system = listOf(PromptBlock("identity", "You operate a phone.")),
            tools = emptyList(),
            cache = CacheLayout.NONE,
            contextEdits = ContextEditPolicy.ClientSide,
        )

    /** Call [n]'s observation of `s<n>` with a frame, shown to the model. */
    private fun observed(n: Int): List<SessionEvent> {
        val call = ToolCallId("c$n")
        val result =
            ToolResult(
                ToolStatus.OK,
                listOf(Part.Text("screen s$n"), Part.Text("附图："), png),
                buildJsonObject {
                    put(ToolResult.SCREEN, "s$n")
                    putScreenPart(0, ScreenForm.PAGE)
                },
            )
        return listOf(
            ScreenJudged(call, SnapshotId("s$n"), JudgmentPurpose.TOOL, JudgmentOutcome.SHOWN),
            ToolResultRecorded(call, "phone_observe", result),
        )
    }

    /** Four observations: the first one's frame and page are past what is kept. */
    private val history = (1..4).flatMap(::observed)

    private val passed = mutableListOf<ModelError>()
    private val end = Chain<RequestFailure, Recovery> { input -> Recovery.Fail.also { passed += input.error } }

    private suspend fun recover(
        log: Log,
        error: ModelError = overflow,
        prune: OverflowPrune = OverflowPrune(),
    ): Recovery = prune.intercept(RequestFailure(error, 1, 0, log), end)

    private val forced =
        listOf(
            CompactionStarted(CompactionTrigger.OVERFLOW),
            CompactionPrune(listOf(Part.Text(PruneTexts().screenOmitted), Part.Text(PruneTexts().imageOmitted))),
            CompactionEnded(CompactionOutcome.COMPLETED),
        )

    @Test
    fun `an overflow prunes old results whatever the threshold and retries at once`() =
        runTest {
            for (protocol in listOf(ModelProtocol.OPENAI_RESPONSES, ModelProtocol.OPENAI_CHAT_COMPLETIONS)) {
                val log = Log(listOf(header(protocol)) + history)
                assertEquals(Recovery.Retry(0), recover(log), "$protocol")
                assertEquals(forced, log.appended, "$protocol")
                assertEquals(SurfaceOp.Replace(3, 3), log.records[log.records.size - 2].surfaceOp)
            }
            assertEquals(emptyList<ModelError>(), passed)
        }

    @Test
    fun `an overflow again with nothing left to prune goes down the chain`() =
        runTest {
            val log = Log(listOf(header(ModelProtocol.OPENAI_RESPONSES)) + history)
            recover(log)
            assertEquals(Recovery.Fail, recover(log))
            assertEquals(
                listOf(CompactionStarted(CompactionTrigger.OVERFLOW), CompactionEnded(CompactionOutcome.SKIPPED)),
                log.appended.drop(forced.size),
            )
            assertEquals(listOf<ModelError>(overflow), passed)
        }

    @Test
    fun `on the Anthropic path an overflow goes down the chain and nothing is written`() =
        runTest {
            val log =
                Log(listOf(header(ModelProtocol.OPENAI_RESPONSES)) + history + header(ModelProtocol.ANTHROPIC_MESSAGES))
            assertEquals(Recovery.Fail, recover(log))
            assertEquals(emptyList<SessionEvent>(), log.appended)
            assertEquals(listOf<ModelError>(overflow), passed)
        }

    @Test
    fun `back on a client-side protocol after the Anthropic path an overflow prunes again`() =
        runTest {
            for (protocol in listOf(ModelProtocol.OPENAI_RESPONSES, ModelProtocol.OPENAI_CHAT_COMPLETIONS)) {
                val log = Log(listOf(header(ModelProtocol.ANTHROPIC_MESSAGES)) + history + header(protocol))
                assertEquals(Recovery.Retry(0), recover(log), "$protocol")
                assertEquals(forced, log.appended, "$protocol")
            }
            assertEquals(emptyList<ModelError>(), passed)
        }

    @Test
    fun `without a header yet the log is not append-only`() =
        runTest {
            val log = Log(history)
            assertEquals(Recovery.Retry(0), recover(log))
            assertEquals(forced, log.appended)
        }

    @Test
    fun `other errors go down the chain untouched`() =
        runTest {
            val log = Log(listOf(header(ModelProtocol.OPENAI_RESPONSES)) + history)
            val server = ModelError.Server(500, "boom")
            assertEquals(Recovery.Fail, recover(log, server))
            assertEquals(emptyList<SessionEvent>(), log.appended)
            assertEquals(listOf<ModelError>(server), passed)
        }

    @Test
    fun `it keeps what its configuration keeps`() =
        runTest {
            val log = Log(listOf(header(ModelProtocol.OPENAI_RESPONSES)) + history)
            assertEquals(
                Recovery.Fail,
                recover(log, prune = OverflowPrune(PruneConfig(keepImages = 4, keepScreens = 4))),
            )
            assertEquals(
                listOf(CompactionStarted(CompactionTrigger.OVERFLOW), CompactionEnded(CompactionOutcome.SKIPPED)),
                log.appended,
            )
        }
}
