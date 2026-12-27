package dev.phoneagent.app.setup

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import androidx.core.content.edit
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adb.BuiltinAdb
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.editNow
import dev.phoneagent.app.adb.pairingPorts
import dev.phoneagent.app.helper.AidlSelfGrant
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.app.service.AgentAccessibilityService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The setup's work that outlives a screen: what the user starts from the setup or the notification
 * runs in the process's own scope, so leaving the page cuts nothing off. One per process ([of]).
 * Making it touches no disk, as the screens make it on the main thread: the setup's preferences are
 * first read on the scope's io dispatcher, or by the first read of [pairingState] or [autoSetup]'s
 * state (the facts read them on theirs).
 */
internal class SetupCoordinator private constructor(
    app: Context,
    config: SetupConfig,
    io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + io + logCrashes)
    private val notifier = PairingNotifier(app, config)
    private val search =
        PairingSearch(
            ports = { pairingPorts(app) },
            scope = scope,
            config = config,
            now = SystemClock::elapsedRealtime,
            extended = notifier::extendTo,
            ended = ::searchEnded,
        )
    private val pairingCore =
        Pairing(
            client = adbClient(app),
            search = search,
            note = PrefsPairingNote(app),
            paired = {
                unpairing.paired()
                HelperAutoLaunch.startIfPaired(app)
            },
        )

    /** The pairing the user does from the setup and the notification. */
    val pairing: PairingFlow = PairingFlow(pairingCore, notifier, scope, config.replyBudgetMs)

    /** Where that pairing stands; the first read reads the setup's preferences. */
    val pairingState: StateFlow<PairingState> get() = pairingCore.state

    /** The unpairing the user asks for on the setup page. */
    val unpairing: Unpairing = Unpairing(scope, pairingCore::forget) { HelperAutoLaunch.unpair(app) }

    private val askedNote = PrefsNotificationsAsked(app)

    private val settings = AndroidSecureSettings(app.contentResolver)
    private val switch = AccessibilitySwitch(settings, app.packageName, SERVICE)::turnOn

    /** The automatic steps, which watch the helper and the service from the start. */
    val autoSetup: AutoSetup =
        AutoSetup(
            note = PrefsAgreementNote(app),
            helper = lazy { HelperAutoLaunch.helperOf(HelperClient.of(app)) },
            held = {
                app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
            },
            grantOf = { AidlSelfGrant(it.core) },
            switch = switch,
            repair = AccessibilityRepair(
                settings,
                app.packageName,
                SERVICE,
                switch,
                AgentAccessibility.host,
                config,
            )::repair,
            unlocked = { app.getSystemService(UserManager::class.java).isUserUnlocked },
            budget =
                RepairBudget(
                    PrefsRepairLog(app),
                    SystemClock::elapsedRealtime,
                    config.a11yRepairLimit,
                    config.a11yRepairWindowMs,
                ),
            probeScreens = { AppSurfaces.of(app).reprobe() },
            launches =
                object : AutoLaunches {
                    override suspend fun stop(noted: (saved: Boolean) -> Unit) =
                        HelperAutoLaunch.stopLaunches(app, noted)

                    override fun resume() = HelperAutoLaunch.resumeLaunches(app)
                },
            service = AgentAccessibility.host,
            connectTimeoutMs = config.a11yConnectTimeoutMs,
            scope = scope,
        ).also { it.start() }

    init {
        // For the process's life: a service that crashes while no screen shows is repaired too.
        StuckWatch(
            listed = { serviceListed(settings, app.packageName, SERVICE) },
            service = AgentAccessibility.host,
            changes = accessibilityChanges(app.contentResolver),
            graceMs = config.a11yStuckGraceMs,
            onStuck = { autoSetup.repairStuck() },
        ).start(scope)
    }

    /**
     * The setup page has the system ask for the notification permission now, or has its answer:
     * noted on the io dispatcher, for good.
     */
    fun notificationsAsked() {
        scope.launch { askedNote.write() }
    }

    private fun searchEnded() {
        pairingCore.searchEnded()
        notifier.withdraw()
    }

    companion object {
        @Volatile
        private var instance: SetupCoordinator? = null

        /** The process's coordinator. */
        fun of(context: Context): SetupCoordinator =
            instance ?: synchronized(this) {
                instance ?: SetupCoordinator(context.applicationContext, SetupConfig()).also { instance = it }
            }

        private val logCrashes =
            CoroutineExceptionHandler { _, failure ->
                // Only the class: a message may hold a setting's value or a port.
                Log.e(TAG, "setup work failed: ${failure.javaClass.name}")
            }
    }
}

/** The built-in adb client's pairing; it needs Android 12, and the setup offers pairing from 14 on. */
private fun adbClient(app: Context): PairingClient =
    PairingClient { port, code ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BuiltinAdb.of(app).pair(port, code.digits)
        } else {
            error("the built-in adb client needs Android 12")
        }
    }

/**
 * [PairingNote] in the setup's preferences, by the problem's name; a name this release does not
 * know reads as none.
 */
internal class PrefsPairingNote(
    app: Context,
) : PairingNote {
    private val prefs: SharedPreferences by lazy { setupPrefs(app) }

    override fun read(): PairingProblem? =
        prefs.getString(LAST_PAIRING_FAILURE, null)?.let { name ->
            PairingProblem.entries.firstOrNull { it.name == name }
        }

    override fun write(problem: PairingProblem?) {
        prefs.edit {
            if (problem ==
                null
            ) {
                remove(LAST_PAIRING_FAILURE)
            } else {
                putString(LAST_PAIRING_FAILURE, problem.name)
            }
        }
    }
}

/** [AgreementNote] in the setup's preferences; none there reads as not agreed. */
internal class PrefsAgreementNote(
    app: Context,
) : AgreementNote {
    private val prefs: SharedPreferences by lazy { setupPrefs(app) }

    override fun read(): Boolean = prefs.getBoolean(AUTO_SETUP_AGREED, false)

    override fun write(agreed: Boolean): Boolean {
        // Taken back, at once: lost with the process, the next one would act against the user's word.
        if (!agreed) return prefs.editNow { putBoolean(AUTO_SETUP_AGREED, false) }
        prefs.edit { putBoolean(AUTO_SETUP_AGREED, true) }
        return true
    }
}

/**
 * Whether the setup page had the system ask for the notification permission, in the setup's
 * preferences; none there reads as never asked. It is this phone's setup state only: no session log
 * has it, nothing uploads it, and clearing the app's data forgets it, as the system then forgets
 * the answer. Written at once, not later, as the system asks, and again with its answer: the
 * process may be killed while the system asks, before the first write.
 */
internal class PrefsNotificationsAsked(
    app: Context,
) {
    private val prefs: SharedPreferences by lazy { setupPrefs(app) }

    fun read(): Boolean = prefs.getBoolean(NOTIFICATIONS_ASKED, false)

    fun write() {
        prefs.edit(commit = true) { putBoolean(NOTIFICATIONS_ASKED, true) }
    }
}

/**
 * [RepairLog] in the setup's preferences, the times joined by commas; what is no time reads as
 * none, as losing them only lets the app repair again. Written at once, not later: a repair may be
 * followed by a crash of this process.
 */
internal class PrefsRepairLog(
    app: Context,
) : RepairLog {
    private val prefs: SharedPreferences by lazy { setupPrefs(app) }

    override fun read(): List<Long> =
        prefs
            .getString(A11Y_REPAIRS, null)
            ?.split(',')
            ?.mapNotNull(String::toLongOrNull)
            .orEmpty()

    override fun write(times: List<Long>) {
        prefs.edit(commit = true) { putString(A11Y_REPAIRS, times.joinToString(",")) }
    }
}

/** The setup's own preferences: small, and losing them only makes the setup ask again. */
internal fun setupPrefs(context: Context): SharedPreferences =
    context.applicationContext.getSharedPreferences(SETUP_PREFS, Context.MODE_PRIVATE)

private const val SETUP_PREFS = "setup"
private const val LAST_PAIRING_FAILURE = "last_pairing_failure"
private const val AUTO_SETUP_AGREED = "auto_setup_agreed"
private const val A11Y_REPAIRS = "a11y_repairs"
private const val NOTIFICATIONS_ASKED = "notifications_asked"

/** Our accessibility service's class. */
private val SERVICE: String = AgentAccessibilityService::class.java.name
private const val TAG = "PhoneAgentSetup"
