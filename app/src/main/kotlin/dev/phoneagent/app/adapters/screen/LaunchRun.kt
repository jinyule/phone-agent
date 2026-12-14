package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Status.LaunchRefused
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind

/**
 * One `ScreenPort.launch`: build the whitelisted intent, start it on the surface's display
 * (`ScreenSystem.start` passes the launch display id and whether a cold start is asked for), wait
 * for the expected app to reach the front, settle and read back at the detail of [base] (the latest
 * screen, `null` before any), and diff [base] with the screen after. An app is opened when the
 * top-most app window of the read back is its: the wait only decides how long
 * to wait, and one whose top-most app window cannot be read is not confirmed; a failure names the
 * app on top of the read back. A start the helper did warm although a cold one was asked for
 * carries [OutcomeNote.NOT_RESTARTED], opened or not.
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
                is StartResult.Refused -> ActionOutcome(LaunchRefused(started.refusal), ActionOutcome.Effect.UNKNOWN)
                is StartResult.Failed -> Outcomes.failed(started.reason)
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
                reached(target, ScreenReader.topPackage(host.windowsOn(displayId)), before)
            }
        watch.awaitSettled(timings.settleCapMs)
        val readBack = parts.observer.readBack(host, geometry, before.detail)
        val after = readBack.snapshot
        // The read after may have been made again while the display showed no window:
        // its top-most app window is what counts, the one the wait above looked at too.
        val status =
            if (target is LaunchTarget.App && readBack.topApplication != target.packageName) {
                val note =
                    when {
                        warm -> STARTED_WARM
                        target.cold && parts.surface.kind == SurfaceKind.MAIN -> COLD_NOT_RESTARTED
                        else -> ""
                    }
                ActionOutcome.Status.Failed(notOpened(target.packageName, arrived, readBack) + note)
            } else {
                ActionOutcome.Status.Ok
            }
        val diff = base?.let { parts.analyzer.diff(it.snapshot, after) }
        val notes = if (warm) setOf(OutcomeNote.NOT_RESTARTED) else emptySet()
        return ActionOutcome(status, before.effectOf(after), after = after, diff = diff, notes = notes)
    }

    /**
     * Why [app] is not confirmed opened, [arrived] whether the wait saw it on top. The app on top
     * of [readBack] is named by its package; a window on top whose package
     * cannot be read is not confirmed, and with no app window on top none is named.
     */
    private fun notOpened(
        app: String,
        arrived: Boolean,
        readBack: ReadBack,
    ): String {
        val within = "within ${timings.launchWaitMs} ms"
        val top = readBack.topApplication
        return when {
            readBack.topUnreadable -> "could not confirm $app came to the front $within: $UNREADABLE_TOP"
            top == null && arrived -> "$app came to the front $within but is not on top any more"
            top == null -> "$app did not come to the front $within"
            arrived -> "$app came to the front $within but $top is on top now"
            else -> "$app did not come to the front $within; $top is on top"
        }
    }

    /**
     * Whether [target] reached the front, [top] the package of the top-most app window now
     * ([ScreenReader.topPackage]). One with no package to wait for did once another app is known to
     * be on top: not a window whose package cannot be read, nor one under it.
     */
    private fun reached(
        target: LaunchTarget,
        top: String?,
        before: Baseline,
    ): Boolean =
        when (target) {
            is LaunchTarget.App -> top == target.packageName
            is LaunchTarget.Link, is LaunchTarget.SystemIntent -> top != null && top != before.read.topApplication
        }

    private companion object {
        /** Why a launch is not confirmed while the top-most app window's package cannot be read. */
        const val UNREADABLE_TOP = "the app window on top cannot be read"

        /**
         * Added to a failed cold launch on the main display: the app cannot restart the process there
         * (see [LaunchIntents.app]); on the agent display the helper tries to.
         */
        const val COLD_NOT_RESTARTED =
            "; a cold launch here does not restart its process, so the app's earlier state may still be there"

        /**
         * Added to a failed launch the helper started without confirming the cold restart asked for:
         * the helper does not tell the reasons apart, so neither does this, and the app's state may
         * have outlived the launch, as the note of a done one says.
         */
        const val STARTED_WARM =
            "; a restart of its process was not confirmed, so the app's earlier state may still be there"
    }
}
