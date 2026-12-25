package dev.phoneagent.app.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import dev.phoneagent.app.adb.keyLeftOf
import dev.phoneagent.app.adb.pairingRecordOf
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.app.service.AgentAccessibilityService
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The facts as Android has them. [changes] watches, while collected:
 * - the settings the steps read (developer options, wireless debugging, the accessibility list and
 *   switch), by ContentObserver;
 * - Wi-Fi networks, with or without internet (wireless debugging needs none), by NetworkCallback:
 *   none reported within [SetupConfig.wifiAnswerMs] counts as no Wi-Fi, before that it is unknown;
 * - the pairing record, by its preferences' change listener, the pairing and the unpairing the user
 *   asked for, and whether some of the key is left after it;
 * - the helper, the launch reports and rounds, and the accessibility connection;
 * - the automatic steps: the user's agreement and the grant ([AutoSetup]);
 * - the background screens' capability, when there are any ([surfaces]), and whether their check
 *   takes longer than [SetupConfig.probeWaitMs].
 * WRITE_SECURE_SETTINGS has no callback, nor has the note that the system asked for notifications
 * (written as it asks); the screens [SetupMonitor.refresh] when they come back.
 * A registration that fails undoes those made before it, and the failure ends [changes]. Until
 * [changes] is collected again nothing watches: Wi-Fi reads as unknown, not as awaiting the
 * system's answer, and no network seen before counts. Each watch keeps what it saw of Wi-Fi on its
 * own ([WifiWatch]): a network callback the system dispatched before a watch ended, or its answer
 * timer, changes only that watch's, which nothing reads any more.
 *
 * Making one touches no disk, as the screens make it on the main thread: the pairing record, the
 * setup's preferences and the [helper] (whose client reads its own preferences) are first reached
 * by [read] and [changes], which run on the monitor's io dispatcher.
 */
@Suppress("LongParameterList") // The feeds [of] wires, one each; the lazy ones read the disk on first use.
internal class AndroidFacts(
    private val app: Context,
    private val helper: Lazy<HelperLauncher.Helper>,
    private val reports: StateFlow<LaunchReport?>,
    private val rounds: StateFlow<Long>,
    private val accessibility: StateFlow<Any?>,
    /** Its first read may read the disk: only where [read] and [changes] run. */
    private val pairingState: Lazy<StateFlow<PairingState>>,
    /** Its first read may read the disk too. */
    private val autoSetup: Lazy<StateFlow<AutoSetupState>>,
    /** `null` in a build where nothing provides them. */
    private val surfaces: Lazy<SurfaceManager?>,
    private val config: SetupConfig,
    private val unpairing: Lazy<StateFlow<UnpairStage?>>,
    /** Its first read reads the disk too. */
    private val keyLeft: Lazy<StateFlow<Boolean>>,
) : FactSource {
    private val resolver = app.contentResolver
    private val notifications by lazy { NotificationManagerCompat.from(app) }
    private val pairing by lazy { pairingRecordOf(app) }
    private val asked = PrefsNotificationsAsked(app)

    /** What [read] reads of Wi-Fi: the watch under way, or one that saw nothing while none is. */
    @Volatile
    private var wifiWatch = WifiWatch()

    /** Whether [changes] failed and is not collected again yet: nothing watches Wi-Fi. */
    @Volatile
    private var unwatched = false

    /** Whether the background screens' check under way took longer than its wait ([screens]). */
    @Volatile
    private var probeLate = false

    override fun read(): SetupFacts {
        val watch = wifiWatch
        val wifi =
            when {
                watch.networks.isNotEmpty() -> true
                watch.answered -> false
                else -> null
            }
        val connected = helper.value.state as? HelperState.Connected
        val auto = autoSetup.value.value
        val channel = notifications.getNotificationChannelCompat(PairingNotifier.CHANNEL)?.importance
        val channelOff = channel == NotificationManagerCompat.IMPORTANCE_NONE
        return SetupFacts(
            sdk = Build.VERSION.SDK_INT,
            wifi = wifi,
            wifiPending = wifi == null && !unwatched,
            developerOptions = readDeveloperOptions(resolver),
            wirelessDebugging = WirelessDebuggingSetting.read(resolver),
            notPaired = pairing.notPaired,
            pairing = pairingState.value.value,
            unpairing = unpairing.value.value,
            keyLeft = keyLeft.value.value,
            notificationsOn = notifications.areNotificationsEnabled(),
            pairingChannelQuiet = !channelOff && channel != null && channel < NotificationManagerCompat.IMPORTANCE_HIGH,
            pairingChannelOff = channelOff,
            notificationsAsked = asked.read(),
            refusals = pairing.refusals,
            helperConnected = connected != null,
            launch = reports.value,
            launchesStopped = pairing.launchesStopped,
            permissionGranted =
                app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED,
            autoSetupAgreed = auto.agreed,
            stopUnsaved = auto.stopUnsaved,
            // Only the helper connected now: one asked before it says nothing about it.
            grant = auto.grant?.takeIf { it.pid == connected?.pid }?.stage,
            // As the watch for a stuck service reads it (StuckWatch).
            accessibilityListed =
                serviceListed(
                    AndroidSecureSettings(resolver),
                    app.packageName,
                    AgentAccessibilityService::class.java.name,
                ),
            accessibilityConnected = accessibility.value != null,
            accessibilitySwitch = auto.accessibility,
            accessibilityRepair = auto.repair,
            capability = surfaces.value?.capability?.value,
            probeLate = probeLate,
        )
    }

    override fun launches(): LaunchMark = LaunchMark(reports.value, rounds.value)

    override val changes: Flow<Unit> =
        merge(
            system(),
            pairingChanges(),
            flow { emitAll(pairingState.value.map {}) },
            flow { emitAll(unpairing.value.map {}) },
            flow { emitAll(keyLeft.value.map {}) },
            flow { emitAll(autoSetup.value.map {}) },
            screens(),
            reports.map {},
            rounds.map {},
            accessibility.map {},
        ).onStart { unwatched = false }
            .onCompletion { ended -> if (ended != null && ended !is CancellationException) unwatchWifi() }

    /**
     * A registration failed: nothing watches until [changes] is collected again. What the network
     * callback saw before is forgotten, as when watching stops ([system]'s close).
     */
    private fun unwatchWifi() {
        wifiWatch = WifiWatch()
        unwatched = true
    }

    private fun system(): Flow<Unit> =
        callbackFlow {
            val watch = WifiWatch().also { wifiWatch = it }
            val observer =
                object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        trySend(Unit)
                    }
                }
            val connectivity = app.getSystemService(ConnectivityManager::class.java)
            val wifi =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        watch.networks += network
                        trySend(Unit)
                    }

                    override fun onLost(network: Network) {
                        watch.networks -= network
                        trySend(Unit)
                    }
                }
            val observing =
                watched().map { uri ->
                    {
                        resolver.registerContentObserver(uri, false, observer)
                        AutoCloseable { resolver.unregisterContentObserver(observer) }
                    }
                }
            val watching =
                registered(
                    observing +
                        {
                            connectivity.registerNetworkCallback(WIFI_REQUEST, wifi)
                            AutoCloseable { connectivity.unregisterNetworkCallback(wifi) }
                        } +
                        { helper.value.addListener { trySend(Unit) } },
                )
            launch {
                delay(config.wifiAnswerMs)
                watch.answered = true
                trySend(Unit)
            }
            awaitClose {
                watching.close()
                // A watch that began since keeps its own.
                if (wifiWatch === watch) wifiWatch = WifiWatch()
            }
        }.conflate()

    /**
     * The background screens' capability. The time runs from when it is seen to be unknown, a check
     * under way: once that is up, [probeLate] is set until a result is seen or watching ends. Checks
     * with no result seen between them count as one, whose time does not start over.
     */
    private fun screens(): Flow<Unit> =
        channelFlow {
            surfaces.value?.capability?.collectLatest { now ->
                probeLate = false
                send(Unit)
                if (now == SurfaceCapability.Unknown) {
                    delay(config.probeWaitMs)
                    probeLate = true
                    send(Unit)
                }
            }
        }.onCompletion { probeLate = false }

    /** The pairing record's changes; registering opens its preferences, so where [changes] runs. */
    private fun pairingChanges(): Flow<Unit> =
        callbackFlow {
            // Referenced until closed: it holds the listener the preferences hold weakly.
            val listening = pairing.addListener { trySend(Unit) }
            awaitClose { listening.close() }
        }.conflate()

    private fun watched() =
        listOf(
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            WirelessDebuggingSetting.uri,
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
        )

    /** What one watch saw of Wi-Fi: the networks reported to it, and whether its answer time passed. */
    private class WifiWatch {
        val networks: MutableSet<Network> = ConcurrentHashMap.newKeySet()

        @Volatile
        var answered = false
    }

    companion object {
        /**
         * The app's facts: its helper client, launch reports and rounds, accessibility connection
         * and agent displays, and the coordinator's pairing, unpairing and automatic steps.
         */
        fun of(
            app: Context,
            config: SetupConfig,
        ): AndroidFacts =
            AndroidFacts(
                app,
                lazy { HelperAutoLaunch.helperOf(HelperClient.of(app)) },
                HelperAutoLaunch.reports,
                HelperAutoLaunch.rounds,
                AgentAccessibility.host,
                lazy { SetupCoordinator.of(app).pairingState },
                lazy { SetupCoordinator.of(app).autoSetup.state },
                lazy { AppSurfaces.of(app) },
                config,
                lazy { SetupCoordinator.of(app).unpairing.state },
                lazy { keyLeftOf(app) },
            )
    }
}

/**
 * Makes [registrations] in order, each returning how to undo it, and returns what undoes them all,
 * the last first. When one throws, those made before it are undone and the failure goes on.
 */
internal fun registered(registrations: List<() -> AutoCloseable>): AutoCloseable {
    val made = ArrayDeque<AutoCloseable>()
    try {
        for (registration in registrations) made.addFirst(registration())
    } finally {
        if (made.size < registrations.size) made.forEach(AutoCloseable::close)
    }
    return AutoCloseable { made.forEach(AutoCloseable::close) }
}

/** Any Wi-Fi network, also one without internet: wireless debugging needs none. */
internal val WIFI_REQUEST: NetworkRequest =
    NetworkRequest
        .Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

/** This app's versionCode, for the diagnostics. */
internal fun versionCode(app: Context): Long {
    val pm = app.packageManager
    val info =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") // The only way before Android 13.
            pm.getPackageInfo(app.packageName, 0)
        }
    return info.longVersionCode
}
