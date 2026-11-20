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

    /** Not bound after every try; the list is as it was before the repair. */
    STUCK,

    /** Our service is no longer listed: someone took it out meanwhile, and it is left out. */
    LEFT_OUT,

    /** The system refused a write: this app may not write secure settings any more. */
    REFUSED,
}

/**
 * Repairs our accessibility service, the class [className] of [packageName], when it is listed and
 * switched on but the system does not bind it ("crashed", design §4.3): takes it out of
 * `enabled_accessibility_services`, waits [SetupConfig.a11yRepairGapMs], turns it on again with
 * [switch] (back at the end, and `accessibility_enabled`, which the system may have cleared while
 * no service was listed), and gives the system [SetupConfig.a11yConnectTimeoutMs] to bind it, as
 * [service] tells. At most [SetupConfig.a11yRepairAttempts] tries, [SetupConfig.a11yRepairBackoffMs]
 * apart; when none binds it, the list is put back as it was before the first. Every other entry is
 * kept as it is.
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
    suspend fun repair(): RepairResult =
        try {
            repaired()
        } catch (refused: SecurityException) {
            // The message names the permission and the caller: only the class.
            Log.w(TAG, "may not repair the accessibility settings: ${refused.javaClass.name}")
            RepairResult.REFUSED
        }

    private suspend fun repaired(): RepairResult {
        val before = settings.string(LIST)
        // Ours is out of the list because a put back was not kept, not because someone took it out.
        var oursOut = false
        for (attempt in 1..config.a11yRepairAttempts) {
            if (attempt > 1) delay(config.a11yRepairBackoffMs)
            val tried = once(oursOut)
            tried.ended?.let { return it }
            oursOut = tried == Tried.NOT_BACK
        }
        return stuck(before, oursOut)
    }

    /** One try: out, a gap, back on, then the wait. */
    private suspend fun once(oursOut: Boolean): Tried {
        val without = AccessibilityList.withoutService(settings.string(LIST), packageName, className)
        if (without == null && !oursOut) return Tried.LEFT_OUT
        without?.let { settings.putString(LIST, it) }
        delay(config.a11yRepairGapMs)
        return when (switch()) {
            SwitchResult.REFUSED -> {
                Tried.REFUSED
            }

            SwitchResult.NOT_KEPT -> {
                if (listed()) Tried.NOT_BOUND else Tried.NOT_BACK
            }

            SwitchResult.ON -> {
                val bound = withTimeoutOrNull(config.a11yConnectTimeoutMs) { service.first { it != null } }
                if (bound == null) Tried.NOT_BOUND else Tried.BOUND
            }
        }
    }

    /**
     * No try bound it: the list as it was before the repair, ours where it was. Unless someone took
     * ours out during the last wait: then it stays out.
     */
    private fun stuck(
        before: String?,
        oursOut: Boolean,
    ): RepairResult {
        val now = settings.string(LIST)
        if (!oursOut && !AccessibilityList.contains(now, packageName, className)) return RepairResult.LEFT_OUT
        if (before != null && now != before) settings.putString(LIST, before)
        return RepairResult.STUCK
    }

    private fun listed(): Boolean = AccessibilityList.contains(settings.string(LIST), packageName, className)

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
