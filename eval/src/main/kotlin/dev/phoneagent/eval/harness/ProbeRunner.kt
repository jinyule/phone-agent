package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.eval.mcp.McpClient
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.Task
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import java.nio.file.Path
import kotlin.time.TimeSource

/**
 * The device probe's runner, which sends no model request: on a task set up as a run
 * of it would be, it calls the phone's tools as the computer of mode A does, over [client] —
 * `phone_launch` of the task's first page of the fake server (on [webPort]), or else of its first
 * app's package in [profile], then `phone_observe`, brief and full. What each call returned, the
 * screen a model would see, goes into the run's directory ([RunWriter.probe]), even when a later
 * call fails. The phone's task the calls ran in is stopped after them ([phone]).
 */
internal class ProbeRunner(
    private val client: McpClient,
    private val phone: PhoneTaskStop,
    private val writer: RunWriter,
    private val profile: DeviceProfile,
    private val webPort: Int,
    private val time: TimeSource = TimeSource.Monotonic,
) : ModeRunner {
    override suspend fun run(
        task: Task,
        dir: Path,
    ): RunOutcome {
        val started = time.markNow()
        val launch =
            task.pages(webPort).firstOrNull()?.let { mapOf("link" to it) }
                ?: mapOf("app" to profile.packageOf(task.apps.first()))
        val calls = mutableListOf<ProbeCall>()
        try {
            for ((tool, arguments) in listOf(LAUNCH to launch, OBSERVE to BRIEF, OBSERVE to FULL)) {
                val given = arguments.mapValues { JsonPrimitive(it.value) } + (ToolCall.REASON to JsonPrimitive(REASON))
                calls += ProbeCall.of(tool, arguments, client.call(tool, JsonObject(given)))
            }
        } finally {
            writer.probe(dir, calls)
        }
        val phoneTask = calls.firstNotNullOfOrNull { it.phoneTask }?.let(::TaskId)
        phoneTask?.let { phone.stop(it) }
        val wallMs = started.elapsedNow().inWholeMilliseconds
        return RunOutcome(RunRecord(wallMs, null, phoneTask, null, null), null)
    }
}

/**
 * One tool call of the probe: the [tool], its [arguments] but the reason, and what the phone
 * returned — its [status] (`_meta`), [isError], the [phoneTask] it ran in, each text block in
 * order, and how many images came with them.
 */
@Serializable
internal data class ProbeCall(
    val tool: String,
    val arguments: Map<String, String>,
    val status: String?,
    val isError: Boolean,
    val phoneTask: String?,
    val texts: List<String>,
    val images: Int,
) {
    companion object {
        /** [tool]'s call with [arguments], as [result] tells of it. */
        fun of(
            tool: String,
            arguments: Map<String, String>,
            result: CallToolResult,
        ): ProbeCall =
            ProbeCall(
                tool,
                arguments,
                result.meta[CallToolResult.STATUS]?.jsonPrimitive?.contentOrNull,
                result.isError,
                result.meta[CallToolResult.TASK]?.jsonPrimitive?.contentOrNull,
                result.content.filterIsInstance<ContentBlock.Text>().map { it.text },
                result.content.count { it is ContentBlock.Image },
            )
    }
}

/** [calls] as `probe.json` holds them. */
internal fun probeJson(calls: List<ProbeCall>): String =
    PROBE_JSON.encodeToString(serializer<List<ProbeCall>>(), calls) + "\n"

/** What the probe's calls of a task returned, in a run's directory. */
internal const val PROBE: String = "probe.json"

private val PROBE_JSON = Json { prettyPrint = true }
private const val LAUNCH = "phone_launch"
private const val OBSERVE = "phone_observe"
private val BRIEF = mapOf("detail" to "brief")
private val FULL = mapOf("detail" to "full")
private const val REASON = "设备探针：看这一屏"
