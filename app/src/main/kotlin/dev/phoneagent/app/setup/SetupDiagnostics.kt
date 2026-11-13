package dev.phoneagent.app.setup

import dev.phoneagent.core.ports.SurfaceCapability

/**
 * "Copy diagnostics" (design §8.4): the setup in enum names, numbers and `true`/`false` only, one
 * `key=value` per token. It never holds free text: no setting value, no capability detail, no port,
 * code, nonce, path or command output, so the user can paste it anywhere. Nothing is uploaded; the
 * screen puts it on the clipboard.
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
            val launch = facts.launch
            if (launch == null) {
                appendLine("launch=$NONE")
            } else {
                val agoS = (nowMs - launch.atMs).coerceAtLeast(0) / MS_PER_S
                appendLine(
                    "launch=${launch.kind} repeats=${launch.repeats} early_exits=${launch.earlyExits} ago_s=$agoS",
                )
            }
            appendLine("refused=${facts.lastRefused} capability=${capabilityName(facts.capability)}")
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
