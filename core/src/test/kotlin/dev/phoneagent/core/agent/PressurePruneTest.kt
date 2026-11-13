package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.CompactionEnded
import dev.phoneagent.core.session.CompactionOutcome
import dev.phoneagent.core.session.CompactionPrune
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionSamples
import dev.phoneagent.core.session.SurfaceOp
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** [PressurePrune]: once per crossing of the threshold, decided from the replies in the log. */
class PressurePruneTest {
    private val threshold = 1_000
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

    private fun reply(
        inputTokens: Int?,
        cacheReadTokens: Int = 0,
    ) = AssistantMessage(
        1,
        SessionSamples.provider,
        SessionSamples.model,
        listOf(Part.Text("看")),
        StopReason.TOOL_USE,
        inputTokens?.let { Usage(it, 1, cacheReadTokens = cacheReadTokens) },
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

    private val passed = mutableListOf<PreStepInput>()
    private val end = Chain<PreStepInput, PreStepResult> { input -> PreStepResult.Proceed.also { passed += input } }

    private suspend fun step(
        log: Log,
        prune: PressurePrune = PressurePrune(threshold),
        chain: Chain<PreStepInput, PreStepResult> = end,
    ): PreStepResult = prune.intercept(PreStepInput(1, 1, log), chain)

    private val pruned =
        listOf(
            CompactionStarted(CompactionTrigger.PRESSURE, threshold),
            CompactionPrune(listOf(Part.Text(PruneTexts().screenOmitted), Part.Text(PruneTexts().imageOmitted))),
            CompactionEnded(CompactionOutcome.COMPLETED),
        )

    @Test
    fun `a reply whose input reached the threshold starts one prune, and the step goes on`() =
        runTest {
            val log = Log(history + reply(threshold - 1) + reply(threshold))
            assertEquals(PreStepResult.Proceed, step(log))
            assertEquals(pruned, log.appended)
            assertEquals(1, passed.size)
            assertEquals(SurfaceOp.Replace(2, 2), log.records[log.records.size - 2].surfaceOp)
        }

    @Test
    fun `input read from the cache counts towards the threshold`() =
        runTest {
            val log = Log(history + reply(threshold, cacheReadTokens = threshold - 1))
            step(log)
            assertEquals(pruned, log.appended)
        }

    @Test
    fun `below the threshold nothing is written`() =
        runTest {
            val log = Log(history + reply(threshold * 2) + reply(threshold - 1))
            assertEquals(PreStepResult.Proceed, step(log))
            assertEquals(emptyList<SessionEvent>(), log.appended)
        }

    @Test
    fun `without a reply that reports usage nothing is written`() =
        runTest {
            for (events in listOf(history, history + reply(null))) {
                val log = Log(events)
                step(log)
                assertEquals(emptyList<SessionEvent>(), log.appended)
            }
        }

    @Test
    fun `a crossing prunes once, until a reply drops below the threshold and the next crosses again`() =
        runTest {
            val log = Log(history + TurnStarted(1) + reply(threshold + 5))
            step(log)
            assertEquals(pruned.map { it::class }, log.appended.map { it::class })
            log.records += SessionRecord(log.records.size + 1L, 0, reply(threshold + 9))
            step(log)
            assertEquals(3, log.appended.size, "still above: no second prune")
            log.records += SessionRecord(log.records.size + 1L, 0, reply(null))
            step(log)
            assertEquals(3, log.appended.size, "a reply without usage changes nothing")
            log.records += SessionRecord(log.records.size + 1L, 0, reply(threshold - 1))
            log.records += SessionRecord(log.records.size + 1L, 0, reply(threshold))
            step(log)
            assertEquals(
                listOf(
                    CompactionStarted(CompactionTrigger.PRESSURE, threshold),
                    CompactionEnded(CompactionOutcome.SKIPPED),
                ),
                log.appended.drop(3),
                "crossed again; nothing more to prune",
            )
        }

    @Test
    fun `a compaction of any trigger since the last reply below the threshold counts`() =
        runTest {
            val overflow =
                listOf(CompactionStarted(CompactionTrigger.OVERFLOW), CompactionEnded(CompactionOutcome.SKIPPED))
            val log = Log(history + reply(threshold - 1) + overflow + reply(threshold))
            step(log)
            assertEquals(emptyList<SessionEvent>(), log.appended)
        }

    @Test
    fun `a compaction cut off between its start and its end is finished in the next step`() =
        runTest {
            val log =
                Log(
                    history + reply(threshold - 1) + reply(threshold) +
                        CompactionStarted(CompactionTrigger.PRESSURE, threshold),
                )
            step(log)
            assertEquals(pruned, log.appended, "nothing was pruned before the cut")
            val cutAfterPrune =
                Log(history + reply(threshold) + CompactionStarted(CompactionTrigger.PRESSURE, threshold))
            cutAfterPrune.records +=
                SessionRecord(cutAfterPrune.records.size + 1L, 0, pruned[1], SurfaceOp.Replace(2, 2))
            step(cutAfterPrune)
            assertEquals(
                listOf(
                    CompactionStarted(CompactionTrigger.PRESSURE, threshold),
                    CompactionEnded(CompactionOutcome.SKIPPED),
                ),
                cutAfterPrune.appended,
                "the prune written before the cut stands and is not written again",
            )
        }

    @Test
    fun `what the chain gives is the step's outcome`() =
        runTest {
            val refuse = PreStepResult.Refuse("no")
            val log = Log(history + reply(threshold))
            assertSame(refuse, step(log, chain = { refuse }))
            assertEquals(pruned, log.appended, "pruned before the rest of the chain")
        }

    @Test
    fun `the threshold for a window is 60 percent of it`() =
        runTest {
            val prune = PressurePrune.forWindow(200_000, PruneConfig(keepImages = 4, keepScreens = 4))
            val below = Log(history + reply(119_999))
            step(below, prune)
            assertEquals(emptyList<SessionEvent>(), below.appended)
            val at = Log(history + reply(120_000))
            step(at, prune)
            assertEquals(
                listOf(
                    CompactionStarted(CompactionTrigger.PRESSURE, 120_000),
                    CompactionEnded(CompactionOutcome.SKIPPED),
                ),
                at.appended,
                "the configuration given keeps all four",
            )
            val kept = Log(history + reply(120_000))
            step(kept, PressurePrune.forWindow(200_000))
            assertEquals(pruned.drop(1), kept.appended.drop(1), "by default the oldest of four goes")
        }

    @Test
    fun `the threshold must be positive`() {
        assertEquals(
            "pruneAboveTokens must be > 0, got 0",
            runCatching { PressurePrune(0) }.exceptionOrNull()?.message,
        )
        PressurePrune(1)
    }
}
