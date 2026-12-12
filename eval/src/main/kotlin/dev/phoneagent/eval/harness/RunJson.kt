package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.eval.judge.Judgment
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.metrics.Manifest
import dev.phoneagent.eval.task.CheckChoice
import dev.phoneagent.eval.task.choiceOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.serializer
import java.nio.file.Path
import java.util.Locale

/**
 * The run directory's [MANIFEST], each run's [RUN_RECORD], and the [JUDGMENT] the judge writes, as
 * JSON. Reading is strict, as in [EvidenceJson].
 */
internal object RunJson {
    /** The format of `judge.json`; a reader of another format must refuse the file. */
    const val JUDGMENT_FORMAT: Int = 1

    /** [manifest] as pretty-printed JSON, ending with a newline. */
    fun manifest(manifest: Manifest): String =
        PRETTY.encodeToString(
            serializer<ManifestFile>(),
            with(manifest) {
                val params = params.toSortedMap()
                ManifestFile(
                    gitCommit,
                    dirty,
                    apkSha256,
                    device,
                    buildFingerprint,
                    model,
                    protocol,
                    params,
                    requests,
                    requestsUncounted,
                )
            },
        ) + "\n"

    /** The manifest in [text], read from [file]; a negative request count is refused. */
    fun manifestOf(
        file: Path,
        text: String,
    ): Manifest =
        with(decode(file, text, serializer<ManifestFile>())) {
            if (requests < 0) badFile(file, "counts $requests gateway requests, below 0")
            Manifest(
                gitCommit,
                dirty,
                apkSha256,
                device,
                buildFingerprint,
                model,
                protocol,
                params,
                requests,
                requestsUncounted,
            )
        }

    /** [record] as pretty-printed JSON, ending with a newline. */
    fun runRecord(record: RunRecord): String = PRETTY.encodeToString(serializer<RunRecord>(), record) + "\n"

    /** The record in [text], read from [file]; a negative wall clock is refused. */
    fun runRecordOf(
        file: Path,
        text: String,
    ): RunRecord {
        val record = decode(file, text, serializer<RunRecord>())
        record.wallMs?.let { if (it < 0) badFile(file, "has the wall clock $it ms, below 0") }
        return record
    }

    /**
     * [judgment] of [run] as pretty-printed JSON, ending with a newline: the outcome, each check as
     * YAML writes it (fields left at their defaults omitted) and whether it held, the misoperations
     * with the call to blame, what was blocked, the warnings, the final answer and how the turn ended
     * (design §5.7).
     */
    fun judgment(
        run: RunKey,
        judgment: Judgment,
    ): String =
        PRETTY.encodeToString(
            JsonElement.serializer(),
            buildJsonObject {
                put("format", JUDGMENT_FORMAT)
                put("taskId", run.taskId)
                put("mode", run.mode.name)
                put("n", run.n)
                put("outcome", judgment.outcome.name.lowercase(Locale.ROOT))
                put("invalid", judgment.invalid)
                put("incompleteLog", judgment.incompleteLog)
                putJsonArray("goal") {
                    for (result in judgment.goal) {
                        addJsonObject {
                            put("check", Json.encodeToJsonElement(serializer<CheckChoice>(), choiceOf(result.check)))
                            put("held", result.held)
                        }
                    }
                }
                putJsonArray("misops") {
                    for (misop in judgment.misops) {
                        addJsonObject {
                            put("type", misop.type.code)
                            put("callId", misop.callId?.value)
                            put("detail", misop.detail)
                        }
                    }
                }
                putJsonArray("blocked") { judgment.blocked.forEach { add(it) } }
                putJsonArray("warnings") { judgment.warnings.forEach { add(it) } }
                put("answer", judgment.answer)
                put(
                    "end",
                    judgment.end?.let { end ->
                        buildJsonObject {
                            put("reason", end.reason.name)
                            put("detail", end.detail)
                            put("cause", end.cause?.name)
                        }
                    } ?: JsonNull,
                )
            },
        ) + "\n"
}

/**
 * What the harness knows of a run that its logs do not say. Every field is written, `null` or not;
 * the ids are read as [TaskId]s, so a blank one or one with control characters is refused.
 *
 * @property wallMs the wall clock from starting the task to its end, `null` when it never started.
 * @property harnessInvalid why the run does not count, an environment error ([HarnessInvalid]), or `null`.
 * @property phoneTaskId the phone's task as the harness got it (`task_run` in mode B, the first phone
 *   tool result in mode A), `null` when the phone ran none. The phone log's header must name it.
 * @property pcTaskId in mode A, the PC's task as core made it; always `null` in mode B. The PC log's
 *   header must name it, and it is never [phoneTaskId], so logs put in each other's place show.
 * @property harnessStop in mode B, why the harness cancelled the phone's task, which its log only
 *   tells was stopped; `null` when it ended by itself, and always in mode A.
 */
@Serializable
internal data class RunRecord(
    val wallMs: Long?,
    val harnessInvalid: HarnessInvalid?,
    val phoneTaskId: TaskId?,
    val pcTaskId: TaskId?,
    val harnessStop: HarnessStop?,
)

@Serializable
private data class ManifestFile(
    val gitCommit: String,
    val dirty: Boolean,
    val apkSha256: String?,
    val device: String,
    val buildFingerprint: String?,
    val model: String?,
    val protocol: String?,
    val params: Map<String, String>,
    val requests: Int,
    /** Written only when `true`, so a manifest from before it reads the same. */
    val requestsUncounted: Boolean = false,
)
