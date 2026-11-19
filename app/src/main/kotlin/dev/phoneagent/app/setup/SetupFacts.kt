package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.core.ports.SurfaceCapability

/** The first Android release with agent displays (Android 14), and so with the whole setup (phase1 D2). */
internal const val BACKGROUND_SCREEN_SDK = 34

/** The first release that blocks "restricted settings", accessibility among them, for sideloaded apps (Android 13). */
internal const val RESTRICTED_SETTINGS_SDK = 33

/**
 * What the setup reads of the phone at one moment. The setup stores none of it: each fact comes from
 * the system or from another part of the app, and the steps are derived from it anew each time, so a
 * killed process, a reboot or a change in the system settings needs no migration.
 *
 * @property sdk `Build.VERSION.SDK_INT`.
 * @property wifi whether a Wi-Fi network is connected (with or without internet); `null` when not
 *   known: before the system first answered, or while nothing watches (watching failed).
 * @property wifiPending [wifi] is `null` because the setup watches and the system has not answered
 *   yet ([SetupConfig.wifiAnswerMs]); `false` when [wifi] is known or nothing watches.
 * @property developerOptions `development_settings_enabled`.
 * @property wirelessDebugging `adb_wifi_enabled`; `null` when this app cannot read it.
 * @property notPaired why the built-in adb client is not paired, or `null` when it is.
 * @property pairing where the pairing the user asked for stands ([SetupCoordinator]).
 * @property notificationsOn this app may post notifications: from Android 13 its permission, and
 *   its switch in the system settings.
 * @property pairingChannelQuiet the pairing notification's channel ([PairingNotifier.CHANNEL]) was
 *   turned below high importance, or off, so the notification does not pop up; `false` before the
 *   channel exists (design §3.1).
 * @property refusals how many searches in a row adbd refused our key, with no launch connecting and
 *   no pairing succeeding since (kept across processes, unlike [launch]'s run).
 * @property helperConnected a helper is connected.
 * @property launch the last automatic launch in this process, or `null` before the first.
 * @property permissionGranted this app holds WRITE_SECURE_SETTINGS.
 * @property accessibilityListed our accessibility service is in `enabled_accessibility_services`
 *   and `accessibility_enabled` is 1.
 * @property accessibilityConnected the system has bound our accessibility service.
 * @property capability the background screen's, or `null` in a build where nothing provides it
 *   (tasks then run on the main screen).
 */
internal data class SetupFacts(
    val sdk: Int,
    val wifi: Boolean?,
    val wifiPending: Boolean,
    val developerOptions: Boolean,
    val wirelessDebugging: Boolean?,
    val notPaired: NotPairedReason?,
    val pairing: PairingState,
    val notificationsOn: Boolean,
    val pairingChannelQuiet: Boolean,
    val refusals: Int,
    val helperConnected: Boolean,
    val launch: LaunchReport?,
    val permissionGranted: Boolean,
    val accessibilityListed: Boolean,
    val accessibilityConnected: Boolean,
    val capability: SurfaceCapability?,
)

/**
 * `enabled_accessibility_services`, read as the system reads it: names separated by `:`, each
 * `package/class`, where a class that starts with `.` is in the package. Nothing is trimmed, as the
 * system trims nothing.
 */
internal object AccessibilityList {
    /** Whether [setting] (`null` when unset) names the class [className] of [packageName]. */
    fun contains(
        setting: String?,
        packageName: String,
        className: String,
    ): Boolean =
        setting.orEmpty().split(SEPARATOR).any { entry ->
            val slash = entry.indexOf('/')
            if (slash <= 0) return@any false
            val owner = entry.substring(0, slash)
            val named = entry.substring(slash + 1)
            owner == packageName && (if (named.startsWith('.')) owner + named else named) == className
        }

    private const val SEPARATOR = ':'
}
