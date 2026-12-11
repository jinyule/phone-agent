package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.rules.TemporaryFolder

/** The ways a `startActivity` reaches the system, from the most to the least preferred. */
internal enum class StartPath {
    /** `startActivityAsUser`. */
    DIRECT,

    /** A build without `startActivityAsUser`: `am start`. */
    AM_WITHOUT_METHOD,

    /** `startActivityAsUser` is there but fails through reflection, then `am start`. */
    AM_AFTER_FAILURE,
    ;

    /**
     * One start on a new agent display of a new [CapabilityHarness] in [folder], taking this path,
     * of the intent [scene] sets up on that display; [cold] as the app asks for it.
     */
    fun start(
        folder: TemporaryFolder,
        cold: Boolean,
        scene: (helper: CapabilityHarness, display: Int) -> Intent,
    ): Started {
        val helper = CapabilityHarness(stateDir = folder.newFolder())
        try {
            val display = helper.display()
            val intent = scene(helper, display)
            val atm = helper.bridge.atm
            val handed = mutableListOf<Int>()
            atm.onStart = { handed += it.flags }
            when (this) {
                DIRECT -> Unit
                AM_WITHOUT_METHOD -> helper.bridge.activityTaskManagerOverride = ActivityTaskManagerWithoutStart(atm)
                AM_AFTER_FAILURE -> atm.startUnavailable = true
            }
            val answer = helper.core.startActivity(display, intent, 0, cold)
            val am = helper.commands.of("am")
            val amStarts = am.filter { it.getOrNull(1) == "start" }.map { it[it.indexOf("-f") + 1].toInt() }
            return Started(answer, handed + amStarts, am.count { it.getOrNull(1) == "force-stop" })
        } finally {
            helper.close()
            assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), helper.wire.uncaught)
        }
    }

    /**
     * The [answer], the flags of every intent handed to the system in order ([flags]: the direct
     * start first, whether it worked or not, then `am start`'s `-f`), and how many force-stops ran.
     */
    data class Started(
        val answer: Int,
        val flags: List<Int>,
        val forceStops: Int,
    ) {
        /** Whether each intent handed to the system carries [flag]. */
        fun with(flag: Int): List<Boolean> = flags.map { it and flag != 0 }
    }

    companion object {
        /** The app's warm launch intent of [target], with the flags the app sets for it. */
        fun warm(target: ComponentName): Intent =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        /** The app's cold launch intent of [target], with the flags the app sets for it. */
        fun cold(target: ComponentName): Intent =
            Intent().setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
