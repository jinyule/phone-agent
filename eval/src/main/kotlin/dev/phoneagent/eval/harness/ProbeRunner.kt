package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.eval.device.oneLine
import dev.phoneagent.eval.mcp.McpClient
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.Task
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The device probe's runner, which sends no model request: on a task set up as a run
 * of it would be, it calls the phone's tools as the computer of mode A does, over [client] —
 * `phone_launch` of the task's first page of the fake server (on [webPort]), or else of its first
 * app's package in [profile], then `phone_observe`, brief and full. What each call returned, the
 * screen a model would see, goes into the run's directory ([RunWriter.probe]), even when a later
 * call fails. The phone's task the calls ran in is stopped after them ([phone]), however they ended,
 * a cancelled probe too, within [PROBE_STOP_DEADLINE]; a stop that fails or does not end in time is
 * logged, and stops the batch, the phone's task perhaps still running (a cancelled probe's
 * cancellation goes on as it was, the failed stop in the harness log alone). Each
 * call is needed: one the phone answers with an error is kept, the calls after it go on, and the
 * probe of the task then fails, which stops the batch.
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
        var unstopped: String? = null
        try {
            try {
                for ((tool, arguments) in listOf(LAUNCH to launch, OBSERVE to BRIEF, OBSERVE to FULL)) {
                    val reason = ToolCall.REASON to JsonPrimitive(REASON)
                    val given = arguments.mapValues { JsonPrimitive(it.value) } + reason
                    calls += ProbeCall.of(tool, arguments, client.call(tool, JsonObject(given)))
                }
            } finally {
                writer.probe(dir, calls)
            }
        } finally {
            unstopped = phoneTask(calls)?.let { stopping(it) }
        }
        val failed =
            calls.firstOrNull { it.isError }?.let {
                "${it.tool} answered an error: ${it.texts.joinToString(
                    " ",
                )}"
            }
        val stop = listOfNotNull(failed?.let { "the probe failed: $it" }, unstopped).joinToString("; ")
        val wallMs = started.elapsedNow().inWholeMilliseconds
        return RunOutcome(
            RunRecord(wallMs, null, phoneTask(calls), null, null),
            stop.takeIf { it.isNotEmpty() }?.let { oneLine("${task.id}: $it") },
        )
    }

    /**
     * Stops [phoneTask], even when the probe was cancelled (its cancellation goes on afterwards), within
     * [PROBE_STOP_DEADLINE]; why it could not, logged, or `null` once it is stopped.
     */
    private suspend fun stopping(phoneTask: TaskId): String? =
        withContext(NonCancellable) {
            val ended = withTimeoutOrNull(PROBE_STOP_DEADLINE) { Stopping(problemStopping(phoneTask)) }
            if (ended != null) return@withContext ended.problem
            val problem =
                "the phone's task ${phoneTask.value} could not be stopped within " +
                    "${PROBE_STOP_DEADLINE.inWholeSeconds} s"
            writer.log(problem)
            problem
        }

    /** Stops [phoneTask]; why it could not, logged, or `null` once it is stopped. */
    private suspend fun problemStopping(phoneTask: TaskId): String? {
        try {
            phone.stop(phoneTask)
        } catch (failure: IOException) {
            // The phone's task may still run, which the next run's slot check would find.
            val problem = oneLine("the phone's task ${phoneTask.value} could not be stopped: ${failure.message}")
            writer.log(problem)
            return problem
        }
        return null
    }
}

/** How a stop of the phone's task ended in time: why it could not, or `null` once it stopped. */
private class Stopping(
    val problem: String?,
)

/** How long the probe waits for the phone's task to stop once its calls ended, however they ended. */
internal val PROBE_STOP_DEADLINE: Duration = 30.seconds

/** The phone's task [calls] ran in: the first one a call names. */
private fun phoneTask(calls: List<ProbeCall>): TaskId? = calls.firstNotNullOfOrNull { it.phoneTask }?.let(::TaskId)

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
