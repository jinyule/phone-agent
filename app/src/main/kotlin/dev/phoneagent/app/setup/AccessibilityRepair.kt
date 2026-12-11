package dev.phoneagent.app.setup

import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** What repairing our accessibility service came to (design §4.3). */
internal enum class RepairResult {
    /** The system bound the service again. */
    REPAIRED,

    /**
     * Not bound after every try. Ours is listed, at the end when the repair put it back; every
     * other entry is as it is now.
     */
    STUCK,

    /** Our service is no longer listed: someone took it out meanwhile, and it is left out. */
    LEFT_OUT,

    /** The system refused a write: this app may not write secure settings any more. */
    REFUSED,
}

/**
 * Repairs our accessibility service, the class [className] of [packageName], when it is listed but
 * the system does not bind it ("crashed", design §4.3): takes it out of
 * `enabled_accessibility_services`, waits [SetupConfig.a11yRepairGapMs], turns it on again with
 * [switch] (back at the end, and `accessibility_enabled`, which the system may have cleared while
 * no service was listed), and gives the system [SetupConfig.a11yConnectTimeoutMs] to bind it, as
 * [service] tells. At most [SetupConfig.a11yRepairAttempts] tries, [SetupConfig.a11yRepairBackoffMs]
 * apart. Bound already when a try would take ours out (the first, or one after a backoff), it is
 * [RepairResult.REPAIRED], and nothing is written for it.
 *
 * It only ever writes our own entry, and the list as it is then: every other entry is kept as it
 * is, also one changed during the repair. The list is one setting, which the platform only lets
 * be written whole: read, changed and written back, an edit another app makes between that read
 * and that write is lost. Whatever way it ends, ours is put back when it is out by
 * the repair's doing (taken out, or put back and that was not kept): when no try binds it, and when
 * the repair is cut short (cancelled, or a read that throws). Put back and read back, then gone, it
 * was taken out by someone else (the user): it stays out ([RepairResult.LEFT_OUT]). A refused write
 * ends it as the list is.
 *
 * The user's choice, on, is what it keeps: nothing here turns on a service that is off. Blocking,
 * as it reads and writes the settings provider; suspends while it waits.
 */
internal class AccessibilityRepair(
    private val settings: SecureSettings,
    private val packageName: String,
    private val className: String,
    private val switch: () -> SwitchResult,
    private val service: StateFlow<Any?>,
    private val config: SetupConfig,
) {
    suspend fun repair(): RepairResult {
        val run = Run()
        try {
            return run.result()
        } finally {
            run.cutShort()
        }
    }

    /** Ours added at the end of the list as it is now, unless it is listed. */
    private fun putBack() {
        val withOurs = AccessibilityList.withService(settings.string(LIST), packageName, className) ?: return
        settings.putString(WrittenSetting.ACCESSIBILITY_SERVICES, withOurs)
    }

    private fun listed(): Boolean = AccessibilityList.contains(settings.string(LIST), packageName, className)

    /** One repair, and whether ours is out of the list by its doing ([oursOut]). */
    private inner class Run {
        /**
         * Ours is out of the list because this repair took it out, or put it back and that was not
         * kept: not because someone else took it out.
         */
        private var oursOut = false

        /** The repair came to a result: [cutShort] has nothing to do. */
        private var over = false

        suspend fun result(): RepairResult = refusedOr().also { over = true }

        /**
         * Cut short, by a cancellation or a read that throws, while ours is out by the repair's doing:
         * ours goes back, then the cancellation or the exception goes on. The put back does not
         * suspend, so a cancellation cannot stop it.
         */
        fun cutShort() {
            if (over || !oursOut) return
            try {
                putBack()
            } catch (refused: SecurityException) {
                // What cut it short goes on, not this; the message names the permission: only the class.
                Log.w(TAG, "may not put the accessibility service back: ${refused.javaClass.name}")
            }
        }

        private suspend fun refusedOr(): RepairResult =
            try {
                repaired()
            } catch (refused: SecurityException) {
                // The message names the permission and the caller: only the class.
                Log.w(TAG, "may not repair the accessibility settings: ${refused.javaClass.name}")
                RepairResult.REFUSED
            }

        private suspend fun repaired(): RepairResult {
            for (attempt in 1..config.a11yRepairAttempts) {
                if (attempt > 1) delay(config.a11yRepairBackoffMs)
                // Bound by now, as late as before ours is taken out: nothing to repair.
                val tried = if (service.value != null) Tried.BOUND else once()
                tried.ended?.let { return it }
            }
            return stuck()
        }

        /** One try: out, a gap, back on, then the wait. */
        private suspend fun once(): Tried {
            val without = AccessibilityList.withoutService(settings.string(LIST), packageName, className)
            if (without == null && !oursOut) return Tried.LEFT_OUT
            oursOut = true
            without?.let { settings.putString(WrittenSetting.ACCESSIBILITY_SERVICES, it) }
            delay(config.a11yRepairGapMs)
            return when (switch()) {
                SwitchResult.REFUSED -> {
                    Tried.REFUSED
                }

                SwitchResult.NOT_KEPT -> {
                    oursOut = !listed()
                    if (oursOut) Tried.NOT_BACK else Tried.NOT_BOUND
                }

                SwitchResult.ON -> {
                    oursOut = false
                    val bound = withTimeoutOrNull(config.a11yConnectTimeoutMs) { service.first { it != null } }
                    if (bound == null) Tried.NOT_BOUND else Tried.BOUND
                }
            }
        }

        /**
         * No try bound it. Ours listed: nothing is written. Out by the repair's doing: put back at the
         * end of the list as it is now. Out after it was put back and read back: someone took it out
         * during the last wait, and it stays out.
         */
        private fun stuck(): RepairResult =
            when {
                listed() -> {
                    RepairResult.STUCK
                }

                !oursOut -> {
                    RepairResult.LEFT_OUT
                }

                else -> {
                    putBack()
                    RepairResult.STUCK
                }
            }
    }

    /** How one try went; [ended] when the repair ends with it. */
    private enum class Tried(
        val ended: RepairResult?,
    ) {
        BOUND(RepairResult.REPAIRED),
        LEFT_OUT(RepairResult.LEFT_OUT),
        REFUSED(RepairResult.REFUSED),

        /** Ours is listed again, but the system did not bind it. */
        NOT_BOUND(null),

        /** Putting ours back was not kept, and it is not listed. */
        NOT_BACK(null),
    }
}

private const val LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
private const val TAG = "PhoneAgentSetup"
