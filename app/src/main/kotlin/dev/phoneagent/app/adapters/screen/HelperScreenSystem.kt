package dev.phoneagent.app.adapters.screen

import android.content.Intent
import android.util.Log
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ports.ActionOutcome.LaunchRefusal
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.privileged.StartResult as HelperStart

/**
 * [ScreenSystem] for the agent display: [start] goes through the helper, which can start on a
 * display this app does not own and try to restart a process for a cold launch; everything
 * else is [base]'s.
 *
 * The helper starts an app by name only, so an intent without one is first resolved to its default
 * handler. When several apps handle it and none is the default, it resolves to the system's chooser,
 * which is not opened on the agent display ([LaunchRefusal.NO_DEFAULT_APP]). A refusal the helper
 * answers is told by its kind only ([StartResult.Refused]); an error or a code this app does not
 * know is a failure ([StartResult.Failed]). [onStarted] gets the package of each start the helper
 * accepted, before [start] returns, so its sound can be muted (D13). A start whose cold restart
 * the helper did not confirm is [StartResult.StartedWarm], and logged; the launch's outcome then
 * says so (`OutcomeNote.NOT_RESTARTED`). A helper that is gone throws
 * [ScreenUnavailableException] with a fixed message (the model sees it), the helper's failure as
 * its cause and in logcat: the display went with it.
 */
internal class HelperScreenSystem(
    private val base: ScreenSystem,
    private val helper: HelperCore,
    private val onStarted: (String) -> Unit,
) : ScreenSystem by base {
    override fun start(
        intent: Intent,
        displayId: Int,
        cold: Boolean,
    ): StartResult {
        val named = intent.component?.packageName ?: intent.`package`
        val target = named ?: base.resolvedPackage(intent)
        return when (target) {
            null -> {
                StartResult.NotFound
            }

            CHOOSER_PACKAGE -> {
                StartResult.Refused(LaunchRefusal.NO_DEFAULT_APP)
            }

            else -> {
                val sent = if (named == null) Intent(intent).setPackage(target) else intent
                val result = resultOf(started(displayId, sent, cold))
                if (result == StartResult.StartedWarm) {
                    Log.i(TAG, "$target was started without a confirmed restart: $NOT_CONFIRMED")
                }
                if (result == StartResult.Started || result == StartResult.StartedWarm) onStarted(target)
                result
            }
        }
    }

    private fun started(
        displayId: Int,
        intent: Intent,
        cold: Boolean,
    ): Int =
        try {
            helper.startActivity(displayId, intent, cold)
        } catch (gone: HelperCallException) {
            // The helper owned the display; without it nothing can be started there. Its own text
            // goes to logcat only: the message reaches the model.
            Log.w(TAG, "the helper did not answer the start on display $displayId", gone)
            throw ScreenUnavailableException(GONE, gone)
        }

    private companion object {
        /** Package of the system's resolver and chooser activities. */
        const val CHOOSER_PACKAGE = "android"

        const val TAG = "PhoneAgentHelperStart"

        /** Why a cold restart may not be confirmed; logged with the start. */
        const val NOT_CONFIRMED = "it has tasks elsewhere, or the restart failed or was not confirmed"

        const val GONE = "the background display is gone with the privileged helper"

        fun resultOf(code: Int): StartResult =
            when (code) {
                HelperStart.OK -> StartResult.Started
                HelperStart.COLD_IGNORED -> StartResult.StartedWarm
                HelperStart.NOT_FOUND -> StartResult.NotFound
                else -> REFUSALS[code]?.let(StartResult::Refused) ?: StartResult.Failed(START_FAILED)
            }
    }
}

private const val START_FAILED = "opening it failed on this device"

/**
 * The kind of each refusal the helper answers a start with; any other code is [START_FAILED]. The
 * kind is all the model is told (core's tool results word it): which page, permission or app op
 * it was is another app's business and goes to logcat on the helper's side.
 */
private val REFUSALS =
    mapOf(
        HelperStart.IN_USE_ON_MAIN to LaunchRefusal.IN_USE_ON_MAIN,
        HelperStart.IN_USE_BY_AGENT to LaunchRefusal.IN_USE_BY_AGENT,
        HelperStart.TASK_ELSEWHERE to LaunchRefusal.TASK_ELSEWHERE,
        HelperStart.LOCKED to LaunchRefusal.LOCKED,
        HelperStart.NOT_EXPORTED to LaunchRefusal.NOT_EXPORTED,
        HelperStart.PERMISSION_NOT_HELD to LaunchRefusal.PERMISSION_NOT_HELD,
        HelperStart.APP_OP_DENIED to LaunchRefusal.APP_OP_UNCONFIRMED,
        HelperStart.ACTION_PERMISSION_NOT_HELD to LaunchRefusal.ACTION_PERMISSION_NOT_HELD,
        HelperStart.REFUSED to LaunchRefusal.REQUEST_REFUSED,
    )
