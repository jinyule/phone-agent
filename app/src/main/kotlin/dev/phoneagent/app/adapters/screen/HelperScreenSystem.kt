package dev.phoneagent.app.adapters.screen

import android.content.Intent
import android.util.Log
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.privileged.StartResult as HelperStart

/**
 * [ScreenSystem] for the agent display: [start] goes through the helper, which can start on a
 * display this app does not own and try to restart a process for a cold launch; everything
 * else is [base]'s.
 *
 * The helper starts an app by name only, so an intent without one is first resolved to its default
 * handler. When several apps handle it and none is the default, it resolves to the system's chooser,
 * which is not opened on the agent display. [onStarted] gets the package of each start the helper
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
                StartResult.Refused(NO_DEFAULT)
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

        const val NO_DEFAULT =
            "several apps can open it and none is the default; open one of them with phone_launch app=… instead"

        fun resultOf(code: Int): StartResult =
            when (code) {
                HelperStart.OK -> StartResult.Started
                HelperStart.COLD_IGNORED -> StartResult.StartedWarm
                HelperStart.NOT_FOUND -> StartResult.NotFound
                else -> StartResult.Refused(REFUSALS[code] ?: START_FAILED)
            }
    }
}

private const val START_FAILED = "opening it failed on this device"

/** The status line of each refusal the helper answers a start with; any other code is [START_FAILED]. */
private val REFUSALS =
    mapOf(
        HelperStart.IN_USE_ON_MAIN to
            "the user has this app open on their screen right now; it cannot be opened in the background",
        HelperStart.IN_USE_BY_AGENT to "another task is using this app",
        HelperStart.TASK_ELSEWHERE to
            "this page of the app reuses its one task, which may be open outside the background display " +
            "(on the user's screen or in their recent apps), so it was not opened here; " +
            "ask the user (ask_user) to swipe the app away in their recent apps, which closes it there, " +
            "then try phone_launch again; if they cannot, end_not_done(cause=blocked) with a summary of why",
        HelperStart.LOCKED to "the phone is locked; nothing is opened while the user is away",
        HelperStart.REFUSED to
            "the helper refused to open it (an internal page of the app, a permission the app lacks, " +
            "or data that cannot be passed)",
        HelperStart.ERROR to START_FAILED,
    )
