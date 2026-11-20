package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind

/**
 * One `ScreenPort.launch`: build the whitelisted intent, start it on the surface's display
 * (`ScreenSystem.start` passes the launch display id and whether a cold start is asked for), wait
 * for the expected app to reach the front, settle and read back at the detail of [base] (the latest
 * screen, `null` before any), and diff [base] with the screen after. An app is opened when it
 * reached the front during the wait or is on top of the read back. A start the helper did warm
 * although a cold one was asked for carries [OutcomeNote.NOT_RESTARTED], opened or not.
 */
internal class LaunchRun(
    private val parts: PortParts,
    private val host: ScreenHost,
    private val geometry: DisplayGeometry,
    private val base: Observed?,
) {
    private val displayId = parts.surface.displayId
    private val timings = parts.timings

    /** Opens [target]. */
    suspend fun launch(target: LaunchTarget): ActionOutcome {
        val built =
            when (target) {
                is LaunchTarget.App -> LaunchIntents.app(target, parts.system::launchIntent)
                is LaunchTarget.Link -> LaunchIntents.link(target)
                is LaunchTarget.SystemIntent -> LaunchIntents.system(target)
            }
        return when (built) {
            is LaunchIntents.Built.Invalid -> {
                Outcomes.failed(built.reason)
            }

            is LaunchIntents.Built.Ready -> {
                if ((built.expectPackage ?: parts.system.resolvedPackage(built.intent)) == parts.system.ownPackage) {
                    Outcomes.OWN_UI
                } else {
                    start(target, built)
                }
            }
        }
    }

    private suspend fun start(
        target: LaunchTarget,
        built: LaunchIntents.Built.Ready,
    ): ActionOutcome {
        val before = parts.observer.baseline(host, geometry, base?.detail ?: SnapshotDetail.BRIEF)
        return ChangeWatch.watching(host.events, displayId, timings) { watch ->
            watch.ignore(before.read.systemBars)
            val cold = target is LaunchTarget.App && target.cold
            when (val started = parts.system.start(built.intent, displayId, cold)) {
                StartResult.Started -> arrive(target, before, watch, warm = false)
                StartResult.StartedWarm -> arrive(target, before, watch, warm = true)
                StartResult.NotFound -> Outcomes.failed("no app on this device opens it")
                is StartResult.Denied -> Outcomes.failed("the system refused to open it: ${started.detail}")
                is StartResult.Refused -> Outcomes.failed(started.reason)
            }
        }
    }

    private suspend fun arrive(
        target: LaunchTarget,
        before: Baseline,
        watch: ChangeWatch,
        warm: Boolean,
    ): ActionOutcome {
        val arrived =
            watch.awaitUntil(timings.launchWaitMs) {
                val top = ScreenReader.topPackage(host.windowsOn(displayId))
                if (target is LaunchTarget.App) top == target.packageName else top != before.read.pkg
            }
        watch.awaitSettled(timings.settleCapMs)
        val readBack = parts.observer.readBack(host, geometry, before.detail)
        val after = readBack.snapshot
        // The read after may have been made again while the display showed no window (WP14 D7):
        // what it found on top counts too, but only the top-most app window, as in the wait above.
        val status =
            if (target is LaunchTarget.App && !arrived && readBack.topApplication != target.packageName) {
                val note =
                    when {
                        warm -> STARTED_WARM
                        target.cold && parts.surface.kind == SurfaceKind.MAIN -> COLD_NOT_RESTARTED
                        else -> ""
                    }
                val within = "within ${timings.launchWaitMs} ms"
                ActionOutcome.Status.Failed(
                    if (readBack.topApplication == null && after.pkg != null) {
                        "could not confirm ${target.packageName} came to the front $within: $UNREADABLE_TOP$note"
                    } else {
                        "${target.packageName} did not come to the front $within$note"
                    },
                )
            } else {
                ActionOutcome.Status.Ok
            }
        val diff = base?.let { parts.analyzer.diff(it.snapshot, after) }
        val notes = if (warm) setOf(OutcomeNote.NOT_RESTARTED) else emptySet()
        return ActionOutcome(status, before.effectOf(after), after = after, diff = diff, notes = notes)
    }

    private companion object {
        /** Why a launch is not confirmed while an app window is read under the top-most one. */
        const val UNREADABLE_TOP = "the app window on top cannot be read"

        /**
         * Added to a failed cold launch on the main display: the app cannot restart the process there
         * (see [LaunchIntents.app]); on the agent display the helper tries to.
         */
        const val COLD_NOT_RESTARTED = "; a cold launch only clears its task, the process was not restarted"

        /**
         * Added to a failed launch the helper started without confirming the cold restart asked for
         * (WP14 §3.6): it does not tell the reasons apart.
         */
        const val STARTED_WARM =
            "; a restart of its process was not confirmed " +
                "(the app has tasks elsewhere, or the restart failed or could not be confirmed)"
    }
}
