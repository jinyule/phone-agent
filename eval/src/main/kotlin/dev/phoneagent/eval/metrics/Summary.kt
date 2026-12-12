package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Judgment
import dev.phoneagent.eval.judge.TurnEnd

/**
 * What a batch ran with (design §5.7), as the harness records it in `manifest.json`.
 *
 * @property gitCommit the commit the harness and the APK were built from.
 * @property dirty whether the work tree had uncommitted changes.
 * @property apkSha256 the SHA-256 of the installed APK, `null` when none was installed.
 * @property device the device profile's id.
 * @property buildFingerprint `getprop ro.build.fingerprint`, `null` when not read.
 * @property model the model, `null` when no model ran (an offline judge).
 * @property protocol the model protocol, `null` with [model].
 * @property params the batch's parameters by name.
 * @property requests the gateway requests the batch counted against its budget, an upper bound of
 *   those sent: mode A counts each one before it sends it, mode B the phone's model test and save
 *   in full before the phone sends any of them, then the most of what the phone's reports and log say
 *   it sent; but see [requestsUncounted].
 * @property requestsUncounted whether the full log of a mode B task could not be read (the phone
 *   was lost, or the log was not found or not readable), so not all it sent was counted: [requests]
 *   has what its reports said, and how many more it sent is unknown.
 */
internal data class Manifest(
    val gitCommit: String,
    val dirty: Boolean,
    val apkSha256: String?,
    val device: String,
    val buildFingerprint: String?,
    val model: String?,
    val protocol: String?,
    val params: Map<String, String>,
    val requests: Int,
    val requestsUncounted: Boolean = false,
)

/** The summary of a batch's [runs] (design §6): its groups, repeats and invalid runs. */
internal data class Summary(
    val manifest: Manifest,
    val runs: List<RunResult>,
) {
    /** The groups, by [groupsOf]. */
    val groups: List<GroupStats> get() = groupsOf(runs)

    /** The repeats of each mode that ran a task more than once. */
    val repeats: List<Repeats> get() = RunMode.entries.mapNotNull { Repeats.of(runs, it) }

    /** The runs that do not count, in run order. */
    val invalid: List<RunResult> get() = runs.filter { it.invalid != null }

    /** The runs whose logs were cut ([Judgment.incompleteLog]), in run order. */
    val incompleteLogs: List<RunResult> get() = runs.filter { it.judgment?.incompleteLog != null }
}

/**
 * How [end] reads in the summary: the reason, then the `end_not_done` cause, or the loop's detail
 * for other reasons. An END_NOT_DONE detail is the model's own summary, which stays in `judge.json`.
 */
internal fun endText(end: TurnEnd): String =
    when {
        end.cause != null -> "${end.reason} (${end.cause})"
        end.detail != null && end.reason != TurnEndReason.END_NOT_DONE -> "${end.reason}: ${end.detail}"
        else -> end.reason.name
    }
