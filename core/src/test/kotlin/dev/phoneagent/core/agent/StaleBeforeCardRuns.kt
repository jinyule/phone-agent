package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.StaleQuery
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolContext
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Samples of the runs that ask the screen port before a card: one `tap` call [C1] of [TAP] [ON] s1. */
internal object StaleSamples {
    val C1 = ToolCallId("c1")
    val ON = SnapshotId("s1")
    val TAP = UiAction.Tap(Target.Ref(ElementRef("e3")))

    /** What the tool answers for a stale [reason]: as a screen action tool, it names the reason in `details`. */
    fun stale(reason: StaleReason): ToolResult =
        ToolResult(
            ToolStatus.ERROR,
            listOf(Part.Text("stale: ${reason.name}")),
            buildJsonObject { put("staleReason", reason.name) },
        )
}

/**
 * A started task whose one `tap` call answers before a card with [answer], by default the stale
 * result of what the port answers for [StaleSamples.TAP]; when it runs, [run] gives its result.
 */
@Suppress("LongParameterList") // Every parameter but the policy has a default; tests name the few they change.
internal suspend fun TestScope.staleRun(
    policy: ScriptedPolicy,
    screen: ScreenPort?,
    config: LoopConfig = LoopConfig(),
    settings: TaskStarted = LoopHarness.ATTENDED,
    onAsked: suspend () -> Unit = {},
    answer: suspend (ToolCall, StaleQuery) -> ToolResult? = { _, query ->
        onAsked()
        query.reasonFor(StaleSamples.TAP, StaleSamples.ON)?.let(StaleSamples::stale)
    },
    run: suspend (ToolCall, ToolContext) -> ToolResult = { _, _ -> ToolResult.ok("done") },
): StaleRun {
    val tool = FakeTool("tap", risk = RiskClass.WRITE, stale = answer, run = run)
    val model = FakeChatModel().calls(call("c1", "tap")).answers("ok")
    val harness =
        LoopHarness(
            this,
            model,
            tools = listOf(tool),
            policy = policy,
            screen = screen,
            config = config,
            settings = settings,
        )
    val loop = harness.start()
    loop.followup(text("点发送"))
    return StaleRun(harness, loop, tool)
}

/** A run of [staleRun]. */
internal class StaleRun(
    val harness: LoopHarness,
    val loop: AgentLoop,
    val tool: FakeTool,
) {
    suspend inline fun <reified T : SessionEvent> events(): List<T> = harness.events().only<T>()

    suspend fun result(): ToolResult = events<ToolResultRecorded>().single().result
}
