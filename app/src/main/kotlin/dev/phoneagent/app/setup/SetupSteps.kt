package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason

/** The steps of the phone setup, in the order the user goes through them. */
internal enum class SetupStep {
    WIFI,
    DEVELOPER_OPTIONS,
    WIRELESS_DEBUGGING,
    PAIRING,

    /** The helper runs (called the "enhanced service" where the user reads it). */
    HELPER,

    /** WRITE_SECURE_SETTINGS, which lets the app turn its accessibility service on. */
    PERMISSION,
    ACCESSIBILITY,
    BACKGROUND_SCREEN,
}

/** Where a step stands. */
internal enum class StepStatus {
    /** Done, or met for now. */
    DONE,

    /** The user has something to do, or something went wrong ([StepView.issue] says what). */
    TODO,

    /** The app is at it; there is nothing to do but wait. */
    WORKING,

    /** Cannot be told (a setting this app cannot read); does not hold the setup up. */
    UNKNOWN,

    /** Not part of the setup on this phone, or not now; not shown. */
    NOT_NEEDED,
}

/** What a step tells the user; each has its own text (`SetupText`). */
internal enum class SetupIssue {
    NO_WIFI,
    DEVELOPER_OPTIONS_OFF,
    DEVELOPER_OPTIONS_UNREADABLE,
    WIRELESS_DEBUGGING_OFF,
    WIRELESS_DEBUGGING_UNREADABLE,
    NOT_PAIRED,
    IDENTITY_REPLACED,

    /** The user unpaired: pair again, or remove what the system kept of the pairing, which this app cannot. */
    USER_UNPAIRED,

    /** [USER_UNPAIRED], and some of the app's key is still stored ([SetupFacts.keyLeft]). */
    USER_UNPAIRED_KEY_LEFT,

    /**
     * The last unpairing did not get all of it done ([UnpairStage.FAILED]): on the pairing step
     * unless [USER_UNPAIRED_KEY_LEFT] says more, and at the page's foot, by the button to unpair again.
     */
    UNPAIR_FAILED,

    /** The pairing the user asked for did not pair ([PairingProblem], one each). */
    PAIRING_NO_SERVICE,
    PAIRING_UNREACHABLE,
    PAIRING_REJECTED,
    PAIRING_WRONG_CODE,
    PAIRING_TIMEOUT,
    PAIRING_ERROR,
    PAIRING_KEY_STORE_FAILED,

    /** What was typed is no pairing code: said next to where it was typed, never on a step. */
    PAIRING_CODE_INVALID,

    /**
     * The pairing notification cannot show, as this app's notifications are off or its channel was
     * turned off, and the code is typed in it (design §3.3): on the pairing step once the user went
     * to pair, with what turns it on; else on the pairing panel.
     */
    PAIRING_NOTIFICATIONS_OFF,
    PAIRING_CHANNEL_OFF,

    /** The pairing notification may not pop up, as its channel was made quiet (design §3.1): on the panel. */
    PAIRING_CHANNEL_QUIET,

    /**
     * adbd refused our key last time, and the launch this process has asked for has no outcome yet:
     * a hint on a step the app is at.
     */
    UNAUTHORIZED_RETRYING,

    /**
     * adbd may have refused our key ([LaunchKind.UNAUTHORIZED], fewer than
     * [SetupConfig.unauthorizedRepeats] refusals in a row on record): try again.
     */
    UNAUTHORIZED_RETRY,

    /** adbd refused our key [SetupConfig.unauthorizedRepeats] times in a row, across processes: pair again. */
    UNAUTHORIZED_PERSISTENT,

    /**
     * The helper is not running, and the user stopped its automatic launches with the automatic
     * steps ([SetupAction.STOP_AUTO_SETUP]): only starting those again, or pairing, launches it.
     */
    LAUNCHES_STOPPED,

    /**
     * The user stopped the automatic steps, and that did not reach the disk
     * ([SetupFacts.stopUnsaved]): at the page's foot, by the button to stop them again.
     */
    STOP_NOT_SAVED,

    /** The helper is not running and the last launch says nothing that still holds: try again. */
    HELPER_STOPPED,
    NO_CONNECTION,
    CONNECTION_ERROR,
    NO_NONCE,
    COMMAND_TOO_LONG,
    COMMAND_REFUSED,
    COMMAND_UNFINISHED,
    COMMAND_EXIT_STATUS,
    NO_HANDOFF,
    TOO_MANY_EARLY_EXITS,
    IDENTITY_UNREADABLE,

    /** The launch failed in a way this app did not foresee: try again, or report it with the diagnostics. */
    UNEXPECTED_FAILURE,

    /**
     * The helper runs but the app may not write secure settings, and the user has not agreed to
     * the automatic steps: they start them, or turn accessibility on by hand.
     */
    PERMISSION_MISSING,

    /** The helper could not grant the permission ([GrantStage.FAILED]): a ROM that blocks it, or by hand. */
    PERMISSION_GRANT_FAILED,

    /** The helper may not grant the permission ([GrantStage.NOT_ALLOWED]): our bug, only to report. */
    PERMISSION_GRANT_REFUSED,
    ACCESSIBILITY_OFF,

    /** [ACCESSIBILITY_OFF] where the system may first ask to allow restricted settings. */
    ACCESSIBILITY_OFF_RESTRICTED,

    /** Listed in the setting, but the system has not bound the service. */
    ACCESSIBILITY_NOT_BOUND,

    /**
     * Listed, and the app's repair could not get the system to bind it (design §4.3): the user
     * turns it off and on again by hand.
     */
    ACCESSIBILITY_STUCK,

    /**
     * Listed and not bound, and the app spent its repairs of the last while
     * ([RepairStage.KEEPS_STOPPING]): the user turns it off and on again by hand, or reports it.
     */
    ACCESSIBILITY_KEEPS_STOPPING,

    /**
     * The app's write of the accessibility settings did not hold ([SwitchStage.NOT_KEPT]), or was
     * refused after the helper was asked for the permission again ([SwitchStage.REFUSED]).
     */
    ACCESSIBILITY_NOT_SAVED,

    /**
     * Ours is not listed though the app may write the settings and the user agreed, with no write
     * of this process that failed: the user turned it off (design §4.2), and it stays off until
     * they turn it on again.
     */
    ACCESSIBILITY_OFF_BY_USER,

    /** The background screen is checked once the helper and accessibility both run; their steps say what is missing. */
    BACKGROUND_SCREEN_NOT_READY,

    /** Both run, but a task uses a background screen: it is checked once no task does. */
    BACKGROUND_SCREEN_IN_USE,

    /** The check has not ended within [SetupConfig.probeWaitMs]: the helper does not answer it; only to report. */
    BACKGROUND_SCREEN_CHECK_LATE,
    BACKGROUND_SCREEN_PROBE_FAILED,
    BACKGROUND_SCREEN_CREATE_FAILED,
}

/**
 * What the user can do from a step. Only [START_AUTO_SETUP] leads to settings written: it is the
 * user's agreement to the automatic steps, which write them (design §2.5).
 */
internal enum class SetupAction {
    /**
     * Pair: search for the pairing dialog, post the pairing notification and open the developer
     * options, where wireless debugging has it (design §2.3 step 3).
     */
    START_PAIRING,

    /**
     * Pair again while the pairing record says paired (design §8.1, §8.2): as [START_PAIRING]. A
     * pairing that succeeds starts the count of refusals over.
     */
    RE_PAIR,

    OPEN_WIFI_SETTINGS,
    OPEN_DEVICE_INFO,
    OPEN_DEVELOPER_OPTIONS,

    /** This app's notification settings. */
    OPEN_NOTIFICATION_SETTINGS,

    /** The pairing notification's channel settings. */
    OPEN_CHANNEL_SETTINGS,

    /**
     * "Open wireless debugging" while the pairing notification cannot show (design §3.3): pairs as
     * [START_PAIRING] does all the same, for a phone whose dialog stays open once the user leaves
     * the settings to type the code in the app.
     */
    PAIR_IN_APP,

    OPEN_ACCESSIBILITY_SETTINGS,

    /** The app's page in the system settings, where restricted settings are allowed. */
    OPEN_APP_INFO,

    /** Launch the helper again now ([dev.phoneagent.app.adb.HelperAutoLaunch.retryNow]). */
    RETRY_LAUNCH,

    /** The page's own "copy diagnostics", on a card whose only way on is to report it. */
    COPY_DIAGNOSTICS,

    /**
     * "Start": the user agrees to the automatic steps, the grant and accessibility ([AutoSetup]),
     * from now on and across processes.
     */
    START_AUTO_SETUP,

    /** "Turn on again" (design §4.2): accessibility is written on again; the user's agreement too. */
    REOPEN_ACCESSIBILITY,

    /**
     * "Probe again": the background screen is checked anew, the helper is asked for the permission
     * anew, and after a write of this process that failed, accessibility is written on again.
     */
    REPROBE,

    /** Unpair, once the user confirmed it: the helper stops and the pairing and its key go ([Unpairing]). */
    UNPAIR,

    /**
     * Stop the automatic steps, once the user confirmed it: takes [START_AUTO_SETUP] back, and no
     * helper is launched by itself any more ([AutoSetup.withdraw]). One that runs goes on.
     */
    STOP_AUTO_SETUP,
}

/** One step as shown: where it stands, what to tell the user, and what they can do. */
internal data class StepView(
    val step: SetupStep,
    val status: StepStatus,
    val issue: SetupIssue? = null,
    val actions: List<SetupAction> = emptyList(),
)

/** Where tasks run. */
internal enum class SetupMode {
    BACKGROUND_SCREEN,
    MAIN_SCREEN,
}

/** Why tasks run on the main screen, when the user should know. */
internal enum class ModeReason {
    API_TOO_OLD,
    PROBE_FAILED,
    CREATE_FAILED,
}

/**
 * The pairing step's panel, where the user types the code in the app (design §3.3): shown while that
 * step is the current one ([SetupView.current]). [busy] while a code is paired with. Once the user went to pair,
 * [notice] says why the pairing notification may not show ([SetupIssue.PAIRING_NOTIFICATIONS_OFF],
 * [SetupIssue.PAIRING_CHANNEL_OFF], [SetupIssue.PAIRING_CHANNEL_QUIET]), with what to do in
 * [noticeActions]. [withoutNotifications] when the step itself asks to turn the notification on: the
 * panel is then the way left ([SetupAction.PAIR_IN_APP]), and [notice] is the last try's problem.
 */
internal data class PairingView(
    val busy: Boolean,
    val notice: SetupIssue? = null,
    val noticeActions: List<SetupAction> = notice?.let(::actions).orEmpty(),
    val withoutNotifications: Boolean = false,
)

/**
 * The setup as shown: every step in order ([SetupStep]), where tasks run, and the pairing panel
 * ([pairing], `null` when it is not shown). [askAgreement] while the page asks the user to agree to
 * the automatic steps ([SetupAction.START_AUTO_SETUP], design §2.5): on the whole setup (Android 14
 * on), before they agreed, while the permission or accessibility is to do; or once they took the
 * agreement back, which stopped the automatic launches ([SetupFacts.launchesStopped]).
 *
 * [pageActions] are the page's own, at its foot beside "copy diagnostics"; none below Android 14.
 * [SetupAction.REPROBE] always, [SetupAction.RE_PAIR] and [SetupAction.UNPAIR] while the pairing
 * record says paired, the latter also while the last unpairing left something to do, and
 * [SetupAction.STOP_AUTO_SETUP] while the user agrees, or stopped them and that was not saved.
 * While a code is paired with there is no unpairing and no stopping, as a pairing that succeeds has
 * the helper launched again. While the app unpairs ([unpairing]) only that shows of the two about
 * the pairing, under way. [notices] say there what one of those actions did not get done.
 *
 * [automatic]: this phone has the pairing and the automatic steps (Android 14 on), so the page says
 * what the app changes itself once the user agrees.
 */
internal data class SetupView(
    val steps: List<StepView>,
    val mode: SetupMode,
    val modeReason: ModeReason?,
    val pairing: PairingView? = null,
    val askAgreement: Boolean = false,
    val pageActions: List<SetupAction> = emptyList(),
    val notices: List<SetupIssue> = emptyList(),
    val automatic: Boolean = false,
    val unpairing: Boolean = false,
) {
    /** The first step that holds the setup up, or `null` when the setup is done. */
    val current: StepView? get() = steps.firstOrNull { it.status == StepStatus.TODO || it.status == StepStatus.WORKING }
}

/**
 * Tunables of the setup, validated on construction (AGENTS §4).
 *
 * @property unauthorizedRepeats after this many searches in a row that adbd refused, counted across
 *   processes by the pairing record ([SetupFacts.refusals]), the user is asked to pair again rather
 *   than to try again: one refusal may be adbd going away right after the handshake.
 *   1..[MAX_REPEATS].
 * @property wifiAnswerMs how long after the setup starts watching the system gets to report a
 *   connected Wi-Fi network before none counts as no Wi-Fi (until then Wi-Fi is unknown, and its
 *   step in progress). 1..[MAX_WAIT_MS].
 * @property keepWatchingMs how long the setup keeps watching the system after its last observer
 *   left (a configuration change, a quick switch to another app). 0..[MAX_WAIT_MS].
 * @property pairingSearchMs how long the search for the pairing dialog's port goes on after the
 *   user's last action on the way to pairing (design §3.2). 1..[MAX_SEARCH_MS].
 * @property pairingPortWaitMs how long a code that comes with no port found yet waits for one
 *   (design §3.2). 1..[MAX_WAIT_MS].
 * @property replyBudgetMs how long the receiver of a code replied to the notification holds its
 *   broadcast at most (design §3.1); the pairing goes on after. 1..[MAX_REPLY_MS], as a broadcast
 *   must end within 10 s.
 * @property pairedNoticeMs how long the notification that says it paired stays. 1..[MAX_WAIT_MS].
 * @property pairingNoticeMs how long the notification that says a code is being paired with stays
 *   at most, should nothing replace it (the process went): longer than a pairing takes, the port
 *   wait and adb's pairing timeout (15 s). 1..[MAX_WAIT_MS].
 * @property a11yConnectTimeoutMs how long the system gets to bind our accessibility service once the
 *   app turned it on (design §4.1). 1..[MAX_WAIT_MS].
 * @property a11yRepairAttempts how often a repair of our accessibility service, listed but not
 *   bound, takes it out and puts it back (design §4.3). 1..[MAX_REPAIRS].
 * @property a11yRepairGapMs how long a repair leaves it out before putting it back. 1..[MAX_WAIT_MS].
 * @property a11yRepairBackoffMs how long a repair waits between two tries. 1..[MAX_WAIT_MS].
 * @property a11yStuckGraceMs how long our accessibility service may be listed but not bound before
 *   it is repaired, from the watch's start or the last change of the settings or of the binding
 *   (design §4.3). 1..[MAX_WAIT_MS].
 * @property a11yRepairLimit how many repairs may start within [a11yRepairWindowMs], counted across
 *   processes ([RepairBudget]); past that the service keeps stopping and the user handles it.
 *   1..[MAX_REPAIR_LIMIT].
 * @property a11yRepairWindowMs the while [a11yRepairLimit] counts over. 1..[MAX_REPAIR_WINDOW_MS].
 * @property probeWaitMs how long the background screens' check may take before the setup says it has
 *   not ended: longer than the longest probe that ends by itself
 *   ([dev.phoneagent.app.adapters.surface.SurfaceConfig.capabilityWaitMs]). 1..[MAX_WAIT_MS].
 */
internal data class SetupConfig(
    val unauthorizedRepeats: Int = 2,
    val wifiAnswerMs: Long = 1_000,
    val keepWatchingMs: Long = 5_000,
    val pairingSearchMs: Long = 600_000,
    val pairingPortWaitMs: Long = 5_000,
    val replyBudgetMs: Long = 8_000,
    val pairedNoticeMs: Long = 5_000,
    val pairingNoticeMs: Long = 30_000,
    val a11yConnectTimeoutMs: Long = 10_000,
    val a11yRepairAttempts: Int = 2,
    val a11yRepairGapMs: Long = 1_000,
    val a11yRepairBackoffMs: Long = 5_000,
    val a11yStuckGraceMs: Long = 5_000,
    val a11yRepairLimit: Int = 3,
    val a11yRepairWindowMs: Long = 600_000,
    val probeWaitMs: Long = 30_000,
) {
    init {
        require(unauthorizedRepeats in 1..MAX_REPEATS) {
            "unauthorizedRepeats must be 1..$MAX_REPEATS, got $unauthorizedRepeats"
        }
        require(wifiAnswerMs in 1..MAX_WAIT_MS) { "wifiAnswerMs must be 1..$MAX_WAIT_MS, got $wifiAnswerMs" }
        require(keepWatchingMs in 0..MAX_WAIT_MS) { "keepWatchingMs must be 0..$MAX_WAIT_MS, got $keepWatchingMs" }
        require(pairingSearchMs in 1..MAX_SEARCH_MS) {
            "pairingSearchMs must be 1..$MAX_SEARCH_MS, got $pairingSearchMs"
        }
        require(pairingPortWaitMs in 1..MAX_WAIT_MS) {
            "pairingPortWaitMs must be 1..$MAX_WAIT_MS, got $pairingPortWaitMs"
        }
        require(replyBudgetMs in 1..MAX_REPLY_MS) { "replyBudgetMs must be 1..$MAX_REPLY_MS, got $replyBudgetMs" }
        require(pairedNoticeMs in 1..MAX_WAIT_MS) { "pairedNoticeMs must be 1..$MAX_WAIT_MS, got $pairedNoticeMs" }
        require(pairingNoticeMs in 1..MAX_WAIT_MS) { "pairingNoticeMs must be 1..$MAX_WAIT_MS, got $pairingNoticeMs" }
        require(a11yConnectTimeoutMs in 1..MAX_WAIT_MS) {
            "a11yConnectTimeoutMs must be 1..$MAX_WAIT_MS, got $a11yConnectTimeoutMs"
        }
        require(a11yRepairAttempts in 1..MAX_REPAIRS) {
            "a11yRepairAttempts must be 1..$MAX_REPAIRS, got $a11yRepairAttempts"
        }
        require(a11yRepairGapMs in 1..MAX_WAIT_MS) { "a11yRepairGapMs must be 1..$MAX_WAIT_MS, got $a11yRepairGapMs" }
        require(a11yRepairBackoffMs in 1..MAX_WAIT_MS) {
            "a11yRepairBackoffMs must be 1..$MAX_WAIT_MS, got $a11yRepairBackoffMs"
        }
        require(a11yStuckGraceMs in 1..MAX_WAIT_MS) {
            "a11yStuckGraceMs must be 1..$MAX_WAIT_MS, got $a11yStuckGraceMs"
        }
        require(a11yRepairLimit in 1..MAX_REPAIR_LIMIT) {
            "a11yRepairLimit must be 1..$MAX_REPAIR_LIMIT, got $a11yRepairLimit"
        }
        require(a11yRepairWindowMs in 1..MAX_REPAIR_WINDOW_MS) {
            "a11yRepairWindowMs must be 1..$MAX_REPAIR_WINDOW_MS, got $a11yRepairWindowMs"
        }
        require(probeWaitMs in 1..MAX_WAIT_MS) { "probeWaitMs must be 1..$MAX_WAIT_MS, got $probeWaitMs" }
    }

    companion object {
        const val MAX_REPEATS: Int = 10
        const val MAX_WAIT_MS: Long = 60_000
        const val MAX_SEARCH_MS: Long = 3_600_000
        const val MAX_REPLY_MS: Long = 9_000
        const val MAX_REPAIRS: Int = 5
        const val MAX_REPAIR_LIMIT: Int = 20
        const val MAX_REPAIR_WINDOW_MS: Long = 86_400_000
    }
}

/**
 * The steps from the facts, a pure function (design §2):
 * - Android 14 and later go the whole way: Wi-Fi, developer options, wireless debugging, pairing,
 *   the helper, the permission, accessibility, the background screen. Below 14 only accessibility
 *   is part of it (main screen only, phase1 D2), turned on by hand.
 * - While a helper is connected, the steps that only serve to launch one (Wi-Fi to pairing) are
 *   met when they hold and not needed when they do not: switching wireless debugging off does not
 *   stop a running helper.
 * - The helper step reads the last launch ([SetupFacts.launch]) for why there is none.
 * - Until the app grants itself WRITE_SECURE_SETTINGS, the permission is only needed for
 *   accessibility: not once accessibility is on. Once the user agreed, the helper is asked for it
 *   ([SetupFacts.grant]); before, the permission and accessibility offer to start the automatic
 *   steps, or to turn accessibility on by hand, and the page asks for the agreement
 *   ([SetupView.askAgreement]). Below 14 there are no automatic steps.
 */
internal class SetupSteps(
    private val config: SetupConfig,
) {
    fun evaluate(facts: SetupFacts): SetupView {
        if (facts.sdk < BACKGROUND_SCREEN_SDK) {
            val accessibility = accessibility(facts, whole = false)
            val steps =
                SetupStep.entries.map { step ->
                    if (step == SetupStep.ACCESSIBILITY) accessibility else StepView(step, StepStatus.NOT_NEEDED)
                }
            return SetupView(steps, SetupMode.MAIN_SCREEN, ModeReason.API_TOO_OLD)
        }
        val developerOptions =
            when (facts.developerOptions) {
                DeveloperOptionsRead.ON -> true
                DeveloperOptionsRead.OFF -> false
                DeveloperOptionsRead.UNKNOWN -> null
            }
        val accessibility = accessibility(facts, whole = true)
        val permission = permission(facts, accessibility.status == StepStatus.DONE)
        val steps =
            listOf(
                wifi(facts),
                launchPath(
                    SetupStep.DEVELOPER_OPTIONS,
                    facts,
                    developerOptions,
                    SetupIssue.DEVELOPER_OPTIONS_OFF,
                    SetupIssue.DEVELOPER_OPTIONS_UNREADABLE,
                ),
                launchPath(
                    SetupStep.WIRELESS_DEBUGGING,
                    facts,
                    facts.wirelessDebugging,
                    SetupIssue.WIRELESS_DEBUGGING_OFF,
                    SetupIssue.WIRELESS_DEBUGGING_UNREADABLE,
                ),
                pairing(facts),
                helper(facts),
                permission,
                accessibility,
                backgroundScreen(facts),
            )
        val capability = facts.capability
        val mode = if (capability is SurfaceCapability.Available) SetupMode.BACKGROUND_SCREEN else SetupMode.MAIN_SCREEN
        val reason = (capability as? SurfaceCapability.Unavailable)?.reason?.let(::modeReason)
        val toDo =
            permission.status == StepStatus.TODO || accessibility.status == StepStatus.TODO || facts.launchesStopped
        val view =
            SetupView(
                steps,
                mode,
                reason,
                askAgreement = !facts.autoSetupAgreed && toDo,
                pageActions = pageActions(facts),
                notices = facts.notices,
                automatic = true,
                unpairing = facts.unpairing == UnpairStage.UNPAIRING,
            )
        return if (view.current?.step == SetupStep.PAIRING) view.copy(pairing = pairingPanel(facts)) else view
    }

    /**
     * The pairing panel, for the pairing step as the current one. What keeps the notification from
     * showing is said once the user went to pair: before that, the permission is still to be asked
     * for. While the step asks to turn the notification on ([notificationsFirst]), the panel is
     * the way left, with the last try's problem.
     */
    private fun pairingPanel(facts: SetupFacts): PairingView {
        val busy = facts.pairing.stage == PairingStage.PAIRING
        if (notificationsFirst(facts) != null) {
            val problem = facts.pairing.problem?.let(PAIRING_PROBLEMS::getValue)
            return PairingView(busy, problem, noticeActions = emptyList(), withoutNotifications = true)
        }
        val asked = facts.pairing.stage != PairingStage.IDLE || facts.pairing.problem != null
        val quiet = SetupIssue.PAIRING_CHANNEL_QUIET.takeIf { facts.pairingChannelQuiet }
        return PairingView(busy, if (asked) notificationsBlocked(facts) ?: quiet else null)
    }

    /**
     * Wi-Fi. While the system has not answered yet ([SetupFacts.wifiPending]) the app is at it,
     * which holds the setup up, so the current step does not move on and come back. Unknown while
     * nothing watches: then no answer is coming, and it holds nothing up.
     */
    private fun wifi(facts: SetupFacts): StepView =
        if (facts.wifiPending && !facts.helperConnected) {
            StepView(SetupStep.WIFI, StepStatus.WORKING)
        } else {
            launchPath(SetupStep.WIFI, facts, facts.wifi, SetupIssue.NO_WIFI, null)
        }

    /** A step on the way to a helper: [met] (`null`: cannot be told), or not needed while a helper runs. */
    private fun launchPath(
        step: SetupStep,
        facts: SetupFacts,
        met: Boolean?,
        issue: SetupIssue,
        unknown: SetupIssue?,
    ): StepView =
        when {
            met == true -> StepView(step, StepStatus.DONE)
            facts.helperConnected -> StepView(step, StepStatus.NOT_NEEDED)
            met == null -> view(step, StepStatus.UNKNOWN, unknown)
            else -> view(step, StepStatus.TODO, issue)
        }

    /**
     * Pairing, a step on the way to a helper: under way while a code is paired with
     * ([PairingStage.PAIRING]); else the last try's problem, or why there is no pairing.
     *
     * Paired, or with a helper running, it holds the setup up only while the user pairs again:
     * while the dialog is searched for, it is to do, with this search's problem if any, so the
     * panel shows. Once that ends it is as before, whatever problem the last try left; the helper
     * step says when the old pairing no longer works, except for an identity a launch cannot use
     * ([identityUnusable]): pairing again is the way on, so this step says so. Whether paired or
     * not, while it asks to turn the notification on first ([notificationsFirst]) it is to do with
     * that.
     */
    private fun pairing(facts: SetupFacts): StepView {
        val step = SetupStep.PAIRING
        val first = notificationsFirst(facts)
        val problem = facts.pairing.problem
        val paired = facts.notPaired == null || facts.helperConnected
        return when {
            facts.pairing.stage == PairingStage.PAIRING -> {
                StepView(step, StepStatus.WORKING)
            }

            // The code is typed in the notification, which cannot show: first turn it on.
            first != null -> {
                view(step, StepStatus.TODO, first)
            }

            paired && facts.pairing.stage == PairingStage.SEARCHING -> {
                view(step, StepStatus.TODO, problem?.let(PAIRING_PROBLEMS::getValue))
            }

            identityUnusable(facts) -> {
                view(step, StepStatus.TODO, SetupIssue.IDENTITY_REPLACED)
            }

            paired -> {
                launchPath(step, facts, facts.notPaired == null, SetupIssue.NOT_PAIRED, null)
            }

            problem != null -> {
                view(step, StepStatus.TODO, PAIRING_PROBLEMS.getValue(problem))
            }

            else -> {
                view(step, StepStatus.TODO, unpaired(facts))
            }
        }
    }

    private fun helper(facts: SetupFacts): StepView {
        val step = SetupStep.HELPER
        return when {
            facts.helperConnected -> {
                StepView(step, StepStatus.DONE)
            }

            // Nothing is launched before a pairing, nor with an identity a launch cannot use; the
            // pairing step says so.
            facts.notPaired != null || identityUnusable(facts) -> {
                StepView(step, StepStatus.TODO)
            }

            facts.launchesStopped -> {
                view(step, StepStatus.TODO, SetupIssue.LAUNCHES_STOPPED)
            }

            else -> {
                val issue = launchIssue(facts)
                if (issue == null) {
                    val refusedBefore = facts.launch == null && facts.refusals > 0
                    val hint = if (refusedBefore) SetupIssue.UNAUTHORIZED_RETRYING else null
                    StepView(step, StepStatus.WORKING, hint)
                } else {
                    view(step, StepStatus.TODO, issue)
                }
            }
        }
    }

    /** What the last launch tells the user, or `null` when there was none yet or another one follows it. */
    private fun launchIssue(facts: SetupFacts): SetupIssue? {
        val launch = facts.launch ?: return null
        return when (launch.kind) {
            // A helper ran (and went away since), or a pairing came after: a launch follows by itself.
            // An identity a launch cannot use is the pairing step's to tell (helper() stops before).
            LaunchKind.LAUNCHED,
            LaunchKind.ALREADY_CONNECTED,
            LaunchKind.NEVER_PAIRED,
            LaunchKind.IDENTITY_REPLACED,
            LaunchKind.USER_UNPAIRED,
            LaunchKind.IDENTITY_UNUSABLE,
            -> {
                null
            }

            LaunchKind.WIRELESS_DEBUGGING_OFF -> {
                if (facts.wirelessDebugging == true) SetupIssue.HELPER_STOPPED else SetupIssue.WIRELESS_DEBUGGING_OFF
            }

            // Counted by the pairing record, across processes: each process starts a run of
            // reports over (the launch's repeats, for the diagnostics only).
            LaunchKind.UNAUTHORIZED -> {
                val persists = facts.refusals >= config.unauthorizedRepeats
                if (persists) SetupIssue.UNAUTHORIZED_PERSISTENT else SetupIssue.UNAUTHORIZED_RETRY
            }

            LaunchKind.NO_CONNECTION,
            LaunchKind.CONNECTION_ERROR,
            LaunchKind.NO_NONCE,
            LaunchKind.COMMAND_TOO_LONG,
            LaunchKind.COMMAND_REFUSED,
            LaunchKind.COMMAND_UNFINISHED,
            LaunchKind.COMMAND_EXIT_STATUS,
            LaunchKind.NO_HANDOFF,
            LaunchKind.TOO_MANY_EARLY_EXITS,
            LaunchKind.IDENTITY_UNREADABLE,
            LaunchKind.UNEXPECTED_FAILURE,
            -> {
                REPORTED.getValue(launch.kind)
            }
        }
    }

    private fun permission(
        facts: SetupFacts,
        accessibilityOn: Boolean,
    ): StepView {
        val step = SetupStep.PERMISSION
        return when {
            facts.permissionGranted -> StepView(step, StepStatus.DONE)

            accessibilityOn -> StepView(step, StepStatus.NOT_NEEDED)

            // Only a connected helper can grant it.
            !facts.helperConnected -> StepView(step, StepStatus.TODO)

            !facts.autoSetupAgreed -> view(step, StepStatus.TODO, SetupIssue.PERMISSION_MISSING)

            else -> permissionAsGranted(facts.grant)
        }
    }

    /**
     * The background screen, as the app checks it by itself: once the helper and accessibility run
     * (until then it is to do, which their steps, before it, hold up) and no task uses one. A check
     * that does not end is said ([SetupFacts.probeLate]); one that failed holds nothing up, as tasks
     * then run on the main screen.
     */
    private fun backgroundScreen(facts: SetupFacts): StepView {
        val step = SetupStep.BACKGROUND_SCREEN
        return when (val capability = facts.capability) {
            null -> {
                StepView(step, StepStatus.NOT_NEEDED)
            }

            SurfaceCapability.Unknown -> {
                if (facts.probeLate) {
                    view(step, StepStatus.TODO, SetupIssue.BACKGROUND_SCREEN_CHECK_LATE)
                } else {
                    StepView(step, StepStatus.WORKING)
                }
            }

            is SurfaceCapability.Available -> {
                StepView(step, StepStatus.DONE)
            }

            is SurfaceCapability.Unavailable -> {
                when (capability.reason) {
                    SurfaceUnavailableReason.API_TOO_OLD -> {
                        StepView(step, StepStatus.NOT_NEEDED)
                    }

                    SurfaceUnavailableReason.PRIVILEGE_NOT_READY -> {
                        if (facts.helperConnected && facts.accessibilityConnected) {
                            StepView(step, StepStatus.WORKING, SetupIssue.BACKGROUND_SCREEN_IN_USE)
                        } else {
                            StepView(step, StepStatus.TODO, SetupIssue.BACKGROUND_SCREEN_NOT_READY)
                        }
                    }

                    SurfaceUnavailableReason.PROBE_FAILED -> {
                        StepView(step, StepStatus.DONE, SetupIssue.BACKGROUND_SCREEN_PROBE_FAILED)
                    }

                    SurfaceUnavailableReason.CREATE_FAILED -> {
                        StepView(step, StepStatus.DONE, SetupIssue.BACKGROUND_SCREEN_CREATE_FAILED)
                    }
                }
            }
        }
    }
}

/** [step] with [issue]'s actions. */
private fun view(
    step: SetupStep,
    status: StepStatus,
    issue: SetupIssue?,
): StepView = StepView(step, status, issue, issue?.let(::actions).orEmpty())

/**
 * Accessibility. On the [whole] setup (Android 14 on), a service that is off offers to start the
 * automatic steps too, until the user agreed; below, it is turned on by hand only. Once the user
 * agreed and the app holds the permission, a service that is not listed is a write that failed,
 * when this process has one, or else one the user turned off; one that is listed is the user's
 * choice still, whatever `accessibility_enabled` says. While the helper is asked for the permission
 * again after a refused write, or a repair runs (when ours is out of the list for a moment too),
 * the app is at it; a repair that got stuck, or none left to start, says so.
 */
private fun accessibility(
    facts: SetupFacts,
    whole: Boolean,
): StepView {
    val step = SetupStep.ACCESSIBILITY
    return when {
        facts.accessibilityListed && facts.accessibilityConnected -> {
            StepView(step, StepStatus.DONE)
        }

        accessibilityUnderWay(facts) -> {
            StepView(step, StepStatus.WORKING)
        }

        facts.accessibilityListed -> {
            view(step, StepStatus.TODO, NOT_BOUND[facts.accessibilityRepair] ?: SetupIssue.ACCESSIBILITY_NOT_BOUND)
        }

        whole && facts.autoSetupAgreed && facts.permissionGranted -> {
            val failed = facts.accessibilitySwitch in FAILED_WRITES
            val issue = if (failed) SetupIssue.ACCESSIBILITY_NOT_SAVED else SetupIssue.ACCESSIBILITY_OFF_BY_USER
            view(step, StepStatus.TODO, issue)
        }

        else -> {
            val restricted = facts.sdk >= RESTRICTED_SETTINGS_SDK
            val issue = if (restricted) SetupIssue.ACCESSIBILITY_OFF_RESTRICTED else SetupIssue.ACCESSIBILITY_OFF
            val start = if (whole && !facts.autoSetupAgreed) listOf(SetupAction.START_AUTO_SETUP) else emptyList()
            StepView(step, StepStatus.TODO, issue, start + actions(issue))
        }
    }
}

/**
 * The permission step as the grant asked of the helper connected now stands. Not asked yet, not
 * answered (the helper's step says it went away), or granted and since taken back: nothing to show
 * but that it is to do.
 */
private fun permissionAsGranted(stage: GrantStage?): StepView {
    val issue =
        when (stage) {
            GrantStage.FAILED -> SetupIssue.PERMISSION_GRANT_FAILED
            GrantStage.NOT_ALLOWED -> SetupIssue.PERMISSION_GRANT_REFUSED
            GrantStage.GRANTING, GrantStage.GRANTED, GrantStage.NO_ANSWER, null -> null
        }
    val status = if (stage == GrantStage.GRANTING) StepStatus.WORKING else StepStatus.TODO
    return StepView(SetupStep.PERMISSION, status, issue, issue?.let(::actions).orEmpty())
}

/** The page's own actions from Android 14 ([SetupView.pageActions]). */
private fun pageActions(facts: SetupFacts): List<SetupAction> {
    val unpairing = facts.unpairing == UnpairStage.UNPAIRING
    val paired = facts.notPaired == null && !unpairing
    val pairingNow = facts.pairing.stage == PairingStage.PAIRING
    val leftToDo = facts.unpairing == UnpairStage.FAILED || facts.unpairedKeyLeft
    return listOfNotNull(
        SetupAction.REPROBE,
        SetupAction.RE_PAIR.takeIf { paired },
        SetupAction.UNPAIR.takeIf { unpairing || ((paired || leftToDo) && !pairingNow) },
        SetupAction.STOP_AUTO_SETUP.takeIf { (facts.autoSetupAgreed || facts.stopUnsaved) && !pairingNow },
    )
}

/** What the page's own actions did not get done ([SetupView.notices]). */
private val SetupFacts.notices: List<SetupIssue>
    get() =
        listOfNotNull(
            SetupIssue.UNPAIR_FAILED.takeIf { unpairing == UnpairStage.FAILED },
            SetupIssue.STOP_NOT_SAVED.takeIf { stopUnsaved },
        )

/** Why there is no pairing, on the pairing step. */
private fun unpaired(facts: SetupFacts): SetupIssue =
    when (facts.notPaired) {
        NotPairedReason.IDENTITY_REPLACED -> {
            SetupIssue.IDENTITY_REPLACED
        }

        NotPairedReason.USER_UNPAIRED -> {
            when {
                facts.unpairedKeyLeft -> SetupIssue.USER_UNPAIRED_KEY_LEFT
                facts.unpairing == UnpairStage.FAILED -> SetupIssue.UNPAIR_FAILED
                else -> SetupIssue.USER_UNPAIRED
            }
        }

        NotPairedReason.NEVER_PAIRED, null -> {
            SetupIssue.NOT_PAIRED
        }
    }

/**
 * The app is at accessibility: turning it on; asking the helper for the permission again after a
 * refused write, while it answers; or repairing it.
 */
private fun accessibilityUnderWay(facts: SetupFacts): Boolean {
    val regranting = facts.accessibilitySwitch == SwitchStage.REFUSED && facts.grant == GrantStage.GRANTING
    return facts.accessibilitySwitch == SwitchStage.SWITCHING ||
        regranting ||
        facts.accessibilityRepair == RepairStage.REPAIRING
}

/** What a service that is listed and not bound tells the user, by the last repair; any other is not bound. */
private val NOT_BOUND: Map<RepairStage, SetupIssue> =
    mapOf(
        RepairStage.STUCK to SetupIssue.ACCESSIBILITY_STUCK,
        RepairStage.KEEPS_STOPPING to SetupIssue.ACCESSIBILITY_KEEPS_STOPPING,
    )

/**
 * The last launch found the stored identity unusable (its sealing key gone, damaged, or no usable
 * key), which a launch does not replace: with a pairing on record and no helper, the user is to
 * pair again. The record is left as it was, so only the launch says so; the next launch reads the
 * identity again.
 */
private fun identityUnusable(facts: SetupFacts): Boolean =
    facts.notPaired == null && !facts.helperConnected && facts.launch?.kind == LaunchKind.IDENTITY_UNUSABLE

/** What keeps the pairing notification from showing at all, or `null` when it can show (design §3.3). */
private fun notificationsBlocked(facts: SetupFacts): SetupIssue? =
    when {
        !facts.notificationsOn -> SetupIssue.PAIRING_NOTIFICATIONS_OFF
        facts.pairingChannelOff -> SetupIssue.PAIRING_CHANNEL_OFF
        else -> null
    }

/**
 * What the pairing step asks to turn on first: the notification cannot show
 * ([notificationsBlocked]) and the user went to pair without it, or a pairing is under way; `null`
 * otherwise. The code is typed in the notification, as leaving the settings closes the dialog.
 */
private fun notificationsFirst(facts: SetupFacts): SetupIssue? =
    notificationsBlocked(facts)?.takeIf {
        facts.pairing.withoutNotifications || facts.pairing.stage != PairingStage.IDLE
    }

/** What the launch kinds that only report themselves tell the user. */
private val REPORTED: Map<LaunchKind, SetupIssue> =
    mapOf(
        LaunchKind.NO_CONNECTION to SetupIssue.NO_CONNECTION,
        LaunchKind.CONNECTION_ERROR to SetupIssue.CONNECTION_ERROR,
        LaunchKind.NO_NONCE to SetupIssue.NO_NONCE,
        LaunchKind.COMMAND_TOO_LONG to SetupIssue.COMMAND_TOO_LONG,
        LaunchKind.COMMAND_REFUSED to SetupIssue.COMMAND_REFUSED,
        LaunchKind.COMMAND_UNFINISHED to SetupIssue.COMMAND_UNFINISHED,
        LaunchKind.COMMAND_EXIT_STATUS to SetupIssue.COMMAND_EXIT_STATUS,
        LaunchKind.NO_HANDOFF to SetupIssue.NO_HANDOFF,
        LaunchKind.TOO_MANY_EARLY_EXITS to SetupIssue.TOO_MANY_EARLY_EXITS,
        LaunchKind.IDENTITY_UNREADABLE to SetupIssue.IDENTITY_UNREADABLE,
        LaunchKind.UNEXPECTED_FAILURE to SetupIssue.UNEXPECTED_FAILURE,
    )

/** What each pairing problem tells the user on the pairing step. */
private val PAIRING_PROBLEMS: Map<PairingProblem, SetupIssue> =
    mapOf(
        PairingProblem.NO_SERVICE to SetupIssue.PAIRING_NO_SERVICE,
        PairingProblem.UNREACHABLE to SetupIssue.PAIRING_UNREACHABLE,
        PairingProblem.REJECTED to SetupIssue.PAIRING_REJECTED,
        PairingProblem.WRONG_CODE to SetupIssue.PAIRING_WRONG_CODE,
        PairingProblem.TIMEOUT to SetupIssue.PAIRING_TIMEOUT,
        PairingProblem.ERROR to SetupIssue.PAIRING_ERROR,
        PairingProblem.KEY_STORE_FAILED to SetupIssue.PAIRING_KEY_STORE_FAILED,
    )

/** Why the main screen, for an agent display that is [reason]. */
private fun modeReason(reason: SurfaceUnavailableReason): ModeReason? =
    when (reason) {
        SurfaceUnavailableReason.API_TOO_OLD -> ModeReason.API_TOO_OLD

        SurfaceUnavailableReason.PROBE_FAILED -> ModeReason.PROBE_FAILED

        SurfaceUnavailableReason.CREATE_FAILED -> ModeReason.CREATE_FAILED

        // Not a reason the user acts on here: the helper's or accessibility's step is.
        SurfaceUnavailableReason.PRIVILEGE_NOT_READY -> null
    }

/** What the user can do about [issue]. */
@Suppress("LongMethod", "CyclomaticComplexMethod") // One flat branch per issue, kept exhaustive by the compiler.
internal fun actions(issue: SetupIssue): List<SetupAction> =
    when (issue) {
        SetupIssue.NO_WIFI -> {
            listOf(SetupAction.OPEN_WIFI_SETTINGS)
        }

        SetupIssue.DEVELOPER_OPTIONS_OFF -> {
            listOf(SetupAction.OPEN_DEVICE_INFO)
        }

        SetupIssue.WIRELESS_DEBUGGING_OFF, SetupIssue.WIRELESS_DEBUGGING_UNREADABLE -> {
            listOf(SetupAction.OPEN_DEVELOPER_OPTIONS)
        }

        SetupIssue.NO_CONNECTION -> {
            listOf(SetupAction.OPEN_DEVELOPER_OPTIONS, SetupAction.RETRY_LAUNCH)
        }

        SetupIssue.UNAUTHORIZED_RETRY,
        SetupIssue.HELPER_STOPPED,
        SetupIssue.CONNECTION_ERROR,
        SetupIssue.COMMAND_REFUSED,
        SetupIssue.COMMAND_UNFINISHED,
        SetupIssue.COMMAND_EXIT_STATUS,
        SetupIssue.NO_HANDOFF,
        SetupIssue.TOO_MANY_EARLY_EXITS,
        SetupIssue.UNEXPECTED_FAILURE,
        -> {
            listOf(SetupAction.RETRY_LAUNCH)
        }

        // Refused again and again while paired: only pairing again helps (design §8.2).
        SetupIssue.UNAUTHORIZED_PERSISTENT -> {
            listOf(SetupAction.RE_PAIR)
        }

        // Shown the first time already, which may be the key store failing for a moment: the
        // cheap way first; pairing again sets the key aside for a new one.
        SetupIssue.IDENTITY_UNREADABLE -> {
            listOf(SetupAction.RETRY_LAUNCH, SetupAction.RE_PAIR)
        }

        // Our own bug, a phone without a boot count, or a check the helper does not answer, which
        // probing again would only wait for: nothing to retry, only to report.
        SetupIssue.NO_NONCE,
        SetupIssue.COMMAND_TOO_LONG,
        SetupIssue.PERMISSION_GRANT_REFUSED,
        SetupIssue.BACKGROUND_SCREEN_CHECK_LATE,
        -> {
            listOf(SetupAction.COPY_DIAGNOSTICS)
        }

        // Not agreed yet: start the automatic steps, or turn accessibility on by hand.
        SetupIssue.PERMISSION_MISSING -> {
            listOf(SetupAction.START_AUTO_SETUP, SetupAction.OPEN_ACCESSIBILITY_SETTINGS)
        }

        SetupIssue.ACCESSIBILITY_OFF,
        SetupIssue.ACCESSIBILITY_NOT_BOUND,
        SetupIssue.ACCESSIBILITY_STUCK,
        SetupIssue.ACCESSIBILITY_KEEPS_STOPPING,
        -> {
            listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS)
        }

        // By hand, or report it: the ROM's own switch for it is not a page this app can open.
        SetupIssue.PERMISSION_GRANT_FAILED -> {
            listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS, SetupAction.COPY_DIAGNOSTICS)
        }

        SetupIssue.ACCESSIBILITY_OFF_RESTRICTED -> {
            listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS, SetupAction.OPEN_APP_INFO)
        }

        // Try the write once more, or turn it on by hand.
        SetupIssue.ACCESSIBILITY_NOT_SAVED -> {
            listOf(SetupAction.REPROBE, SetupAction.OPEN_ACCESSIBILITY_SETTINGS)
        }

        // Agreeing again lets the helper be launched again too; a retry would go against the user's word.
        SetupIssue.LAUNCHES_STOPPED -> {
            listOf(SetupAction.START_AUTO_SETUP)
        }

        // Only the user turns it on again.
        SetupIssue.ACCESSIBILITY_OFF_BY_USER -> {
            listOf(SetupAction.REOPEN_ACCESSIBILITY)
        }

        // Pairing anew: the dialog gives a new code each time it opens.
        SetupIssue.NOT_PAIRED,
        SetupIssue.IDENTITY_REPLACED,
        SetupIssue.PAIRING_NO_SERVICE,
        SetupIssue.PAIRING_UNREACHABLE,
        SetupIssue.PAIRING_REJECTED,
        SetupIssue.PAIRING_WRONG_CODE,
        SetupIssue.PAIRING_TIMEOUT,
        SetupIssue.PAIRING_ERROR,
        SetupIssue.PAIRING_KEY_STORE_FAILED,
        -> {
            listOf(SetupAction.START_PAIRING)
        }

        // The system's own list of paired devices, where only the user removes this app.
        SetupIssue.USER_UNPAIRED, SetupIssue.USER_UNPAIRED_KEY_LEFT, SetupIssue.UNPAIR_FAILED -> {
            listOf(SetupAction.START_PAIRING, SetupAction.OPEN_DEVELOPER_OPTIONS)
        }

        SetupIssue.PAIRING_NOTIFICATIONS_OFF -> {
            listOf(SetupAction.OPEN_NOTIFICATION_SETTINGS)
        }

        SetupIssue.PAIRING_CHANNEL_OFF,
        SetupIssue.PAIRING_CHANNEL_QUIET,
        -> {
            listOf(SetupAction.OPEN_CHANNEL_SETTINGS)
        }

        // What was not saved has its button next to it, at the page's foot.
        // Unreadable developer options leave the next action to the wireless debugging step.
        // A refusal from before waits for the launch under way, the background screen is the
        // app's to settle, and a code that is no code is typed again where it was typed.
        SetupIssue.STOP_NOT_SAVED,
        SetupIssue.DEVELOPER_OPTIONS_UNREADABLE,
        SetupIssue.UNAUTHORIZED_RETRYING,
        SetupIssue.PAIRING_CODE_INVALID,
        SetupIssue.BACKGROUND_SCREEN_NOT_READY,
        SetupIssue.BACKGROUND_SCREEN_IN_USE,
        SetupIssue.BACKGROUND_SCREEN_PROBE_FAILED,
        SetupIssue.BACKGROUND_SCREEN_CREATE_FAILED,
        -> {
            emptyList()
        }
    }
