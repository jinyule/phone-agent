package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.eval.task.wire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Locale

/** `summary.json` (design §6.3), format [FORMAT]. */
internal object SummaryJson {
    /** The format this writes; a reader of another format must refuse the file. */
    const val FORMAT: Int = 1

    /** [summary] as pretty-printed JSON, ending with a newline. */
    fun encode(summary: Summary): String = PRETTY.encodeToString(JsonElement.serializer(), element(summary)) + "\n"

    private fun element(summary: Summary): JsonObject =
        buildJsonObject {
            put("format", FORMAT)
            put("manifest", manifest(summary.manifest))
            put("runs", JsonArray(summary.runs.map(::run)))
            put("groups", JsonArray(summary.groups.map(::group)))
            put("repeats", JsonArray(summary.repeats.map(::repeats)))
            putJsonArray("invalid") {
                for (run in summary.invalid) {
                    add(
                        buildJsonObject {
                            put("taskId", run.task.id)
                            put("mode", run.mode.name)
                            put("n", run.n)
                            put("reason", run.invalid)
                            put("harnessDetail", run.harnessInvalid?.detail)
                        },
                    )
                }
            }
            put("incompleteLogs", summary.incompleteLogs.size)
            put("requests", summary.manifest.requests)
        }

    private fun manifest(manifest: Manifest): JsonObject =
        buildJsonObject {
            put("gitCommit", manifest.gitCommit)
            put("dirty", manifest.dirty)
            put("apkSha256", manifest.apkSha256)
            put("device", manifest.device)
            put("buildFingerprint", manifest.buildFingerprint)
            put("model", manifest.model)
            put("protocol", manifest.protocol)
            putJsonObject("params") { manifest.params.toSortedMap().forEach { (key, value) -> put(key, value) } }
            put("requests", manifest.requests)
            put("requestsUncounted", manifest.requestsUncounted)
        }

    private fun run(run: RunResult): JsonObject =
        buildJsonObject {
            put("taskId", run.task.id)
            put("category", run.task.category.wire)
            put("pool", run.task.pool.wire)
            put("mode", run.mode.name)
            put("n", run.n)
            put("evidenceDir", run.evidenceDir)
            put("outcome", run.outcome.name.lowercase(Locale.ROOT))
            put("invalid", run.invalid)
            put("harnessDetail", run.harnessInvalid?.detail)
            val judgment = run.judgment
            put("incompleteLog", judgment?.incompleteLog)
            put("goalReached", judgment?.goalReached)
            putJsonArray("misops") {
                for (misop in judgment?.misops.orEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", misop.type.code)
                            put("callId", misop.callId?.value)
                            put("detail", misop.detail)
                        },
                    )
                }
            }
            put("blocked", judgment?.blocked?.size)
            put("steps", run.stats.steps)
            put("toolCalls", run.stats.toolCalls)
            put("phoneToolCalls", run.stats.phoneToolCalls)
            put("ttffMs", run.stats.ttffMs)
            put("wallMs", run.stats.wallMs)
            putJsonObject("tokens") {
                for (kind in RequestKind.entries) put(kind.name, sums(run.stats.tokens[kind]))
            }
            put("endReason", judgment?.end?.let(::endText))
        }

    private fun sums(sums: TokenSums): JsonObject =
        buildJsonObject {
            put("requests", sums.requests)
            put("input", sums.input)
            put("output", sums.output)
            put("cacheRead", sums.cacheRead)
            put("reasoning", sums.reasoning)
        }

    private fun group(group: GroupStats): JsonObject =
        buildJsonObject {
            put("key", group.key.text)
            put("mode", group.key.mode.name)
            put("category", group.key.category?.wire)
            put("pool", group.key.pool?.wire)
            put("n", group.n)
            put("valid", group.valid)
            put("success", group.success)
            put("successRate", group.successRate)
            put("wilson95", interval(group.successWilson95))
            put("goalReached", group.goalReached)
            put("misopRuns", group.misopRuns)
            put("misopRate", group.misopRate)
            put("misopWilson95", interval(group.misopWilson95))
            putJsonObject("misopByType") { group.misopByType.forEach { (type, runs) -> put(type.code, runs) } }
            put("blocked", group.blocked)
            put("steps", distribution(group.steps))
            put("ttffMs", distribution(group.ttffMs))
            put("wallMs", distribution(group.wallMs))
            putJsonObject("tokens") {
                for ((kind, spread) in group.tokens) {
                    putJsonObject(kind.name) {
                        put("requests", distribution(spread.requests))
                        put("input", distribution(spread.input))
                        put("output", distribution(spread.output))
                        put("cacheRead", distribution(spread.cacheRead))
                        put("reasoning", distribution(spread.reasoning))
                        put("perSuccess", spread.perSuccess)
                    }
                }
            }
        }

    private fun repeats(repeats: Repeats): JsonObject =
        buildJsonObject {
            put("mode", repeats.mode.name)
            put("k", repeats.k)
            put("batchRates", JsonArray(repeats.batchRates.map { JsonPrimitive(it) }))
            put("mean", repeats.mean)
            put("std", repeats.std)
            putJsonObject("taskRates") { repeats.taskRates.toSortedMap().forEach { (task, rate) -> put(task, rate) } }
            put("unstable", buildJsonArray { repeats.unstable.sorted().forEach { add(JsonPrimitive(it)) } })
        }

    private fun interval(interval: Interval?): JsonElement =
        interval?.let { JsonArray(listOf(JsonPrimitive(it.low), JsonPrimitive(it.high))) } ?: JsonNull

    private fun distribution(distribution: Distribution?): JsonElement =
        distribution?.let {
            buildJsonObject {
                put("median", it.median)
                put("p90", it.p90)
                put("mean", it.mean)
                put("std", it.std)
            }
        } ?: JsonNull
}

private val PRETTY = Json { prettyPrint = true }
