package dev.phoneagent.app.setup

import dev.phoneagent.core.ports.SurfaceCapability

/**
 * "Copy diagnostics" (design §8.4), one `key=value` per token. Only enum names and version numbers,
 * and counts, relative seconds and booleans of fixed meaning; no free text, codes, ports, addresses
 * or names. So no setting value, capability detail, nonce, path or command output either, and the
 * user can paste it anywhere. Nothing is uploaded; the screen puts it on the clipboard.
 */
internal object SetupDiagnostics {
    /** The first line, with the format's version. */
    const val HEADER: String = "phoneagent-setup 1"

    /** The text for [facts] and their [view], [nowMs] on the launch report's clock, from app [versionCode]. */
    fun text(
        facts: SetupFacts,
        view: SetupView,
        nowMs: Long,
        versionCode: Long,
    ): String =
        buildString {
            appendLine(HEADER)
            appendLine("app=$versionCode sdk=${facts.sdk}")
            appendLine("mode=${view.mode} reason=${view.modeReason ?: NONE}")
            for (step in view.steps) {
                append("${step.step}=${step.status}")
                step.issue?.let { append(" issue=$it") }
                appendLine()
            }
            append("pairing=${facts.pairing.stage} pairing_problem=${facts.pairing.problem ?: NONE}")
            append(" pairing_without_notifications=${facts.pairing.withoutNotifications}")
            append(" notifications=${facts.notificationsOn} pairing_channel_quiet=${facts.pairingChannelQuiet}")
            appendLine(" pairing_channel_off=${facts.pairingChannelOff} unpairing=${facts.unpairing ?: NONE}")
            append(
                "key_left=${facts.keyLeft} agreed=${facts.autoSetupAgreed} launches_stopped=${facts.launchesStopped}",
            )
            appendLine(" stop_unsaved=${facts.stopUnsaved}")
            val launch = facts.launch
            if (launch == null) {
                appendLine("launch=$NONE")
            } else {
                val agoS = (nowMs - launch.atMs).coerceAtLeast(0) / MS_PER_S
                appendLine(
                    "launch=${launch.kind} repeats=${launch.repeats} early_exits=${launch.earlyExits} ago_s=$agoS",
                )
            }
            appendLine("refusals=${facts.refusals} capability=${capabilityName(facts.capability)}")
        }

    private fun capabilityName(capability: SurfaceCapability?): String =
        when (capability) {
            null -> NONE

            SurfaceCapability.Unknown -> "UNKNOWN"

            is SurfaceCapability.Available -> if (capability.concurrentTasks) "AVAILABLE_CONCURRENT" else "AVAILABLE"

            // The reason only: the detail is free text from the probe.
            is SurfaceCapability.Unavailable -> capability.reason.name
        }

    private const val NONE = "NONE"
    private const val MS_PER_S = 1_000L
}
