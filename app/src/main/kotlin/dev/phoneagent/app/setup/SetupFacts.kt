package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.core.ports.SurfaceCapability

/** The first Android release with agent displays (Android 14), and so with the whole setup (phase1 D2). */
internal const val BACKGROUND_SCREEN_SDK = 34

/** The first release that blocks "restricted settings", accessibility among them, for sideloaded apps (Android 13). */
internal const val RESTRICTED_SETTINGS_SDK = 33

/**
 * What the setup reads of the phone at one moment. The setup stores none of it but
 * [notificationsAsked], a note of its page's: each other fact comes from the system or from another
 * part of the app, and the steps are derived from it anew each time, so a killed process, a reboot
 * or a change in the system settings needs no migration.
 *
 * @property sdk `Build.VERSION.SDK_INT`.
 * @property wifi whether a Wi-Fi network is connected (with or without internet); `null` when not
 *   known: before the system first answered, or while nothing watches (watching failed).
 * @property wifiPending [wifi] is `null` because the setup watches and the system has not answered
 *   yet ([SetupConfig.wifiAnswerMs]); `false` when [wifi] is known or nothing watches.
 * @property developerOptions whether developer options are on, as far as [readDeveloperOptions] can tell.
 * @property wirelessDebugging `adb_wifi_enabled`; `null` when this app cannot read it.
 * @property notPaired why the built-in adb client is not paired, or `null` when it is.
 * @property pairing where the pairing the user asked for stands ([SetupCoordinator]).
 * @property unpairing where the last unpairing the user asked for in this process stands
 *   ([Unpairing]); `null` before any, and after one that left nothing.
 * @property keyLeft some of the key the user unpaired is still stored, as the disk has it, so across
 *   processes; of no meaning while [notPaired] is not [NotPairedReason.USER_UNPAIRED].
 * @property notificationsOn this app may post notifications: from Android 13 its permission, and
 *   its switch in the system settings.
 * @property pairingChannelQuiet the pairing notification's channel ([PairingNotifier.CHANNEL]) was
 *   turned below high importance but not off, so the notification may not pop up; `false` before
 *   the channel exists (design §3.1).
 * @property pairingChannelOff that channel was turned off (importance none): the notification does
 *   not show at all, as with [notificationsOn] `false` (design §3.3); `false` before it exists.
 * @property notificationsAsked the setup page had the system ask for the notification permission
 *   before, in this app's data ([PrefsNotificationsAsked]): with no rationale to show, the user
 *   denied it for good.
 * @property refusals how many searches in a row adbd refused our key, with no launch connecting and
 *   no pairing succeeding since (kept across processes, unlike [launch]'s run).
 * @property helperConnected a helper is connected.
 * @property launch the last automatic launch in this process, or `null` before the first.
 * @property launchesStopped the user stopped the automatic launches with the automatic steps, and
 *   neither agreed again nor paired since (kept across processes).
 * @property permissionGranted this app holds WRITE_SECURE_SETTINGS.
 * @property autoSetupAgreed the user agreed to the automatic steps, the grant and accessibility
 *   (design §2.5; [AutoSetup]).
 * @property stopUnsaved the user took that agreement back in this process, and it did not reach the
 *   disk ([AutoSetupState.stopUnsaved]): the next process may go on as if they had not.
 * @property grant where the grant asked of the helper connected now stands; `null` while none is
 *   connected, or it was not asked.
 * @property accessibilityListed our accessibility service is in `enabled_accessibility_services`,
 *   whatever `accessibility_enabled` says: the system clears that one while no service is bound
 *   ([serviceListed]). Not listed is the user's choice, or a write that failed.
 * @property accessibilityConnected the system has bound our accessibility service.
 * @property accessibilitySwitch where the app's last turning on of that service in this process
 *   stands ([AutoSetup]); `null` before any.
 * @property accessibilityRepair where the app's last repair of that service in this process stands
 *   ([AutoSetup], design §4.3); `null` before any, and again once the service was bound after one
 *   that got stuck or was refused.
 * @property capability the background screen's, or `null` in a build where nothing provides it
 *   (tasks then run on the main screen).
 * @property probeLate [capability] has been [SurfaceCapability.Unknown], a probe under way, for longer
 *   than [SetupConfig.probeWaitMs] since the setup watches.
 */
internal data class SetupFacts(
    val sdk: Int,
    val wifi: Boolean?,
    val wifiPending: Boolean,
    val developerOptions: DeveloperOptionsRead,
    val wirelessDebugging: Boolean?,
    val notPaired: NotPairedReason?,
    val pairing: PairingState,
    val unpairing: UnpairStage?,
    val keyLeft: Boolean,
    val notificationsOn: Boolean,
    val pairingChannelQuiet: Boolean,
    val pairingChannelOff: Boolean,
    val notificationsAsked: Boolean,
    val refusals: Int,
    val helperConnected: Boolean,
    val launch: LaunchReport?,
    val launchesStopped: Boolean,
    val permissionGranted: Boolean,
    val autoSetupAgreed: Boolean,
    val stopUnsaved: Boolean,
    val grant: GrantStage?,
    val accessibilityListed: Boolean,
    val accessibilityConnected: Boolean,
    val accessibilitySwitch: SwitchStage?,
    val accessibilityRepair: RepairStage?,
    val capability: SurfaceCapability?,
    val probeLate: Boolean,
) {
    /** Whether the user unpaired, and some of the key is still there: unpairing again deletes it. */
    val unpairedKeyLeft: Boolean
        get() = (keyLeft || unpairing == UnpairStage.KEY_LEFT) && notPaired == NotPairedReason.USER_UNPAIRED
}
