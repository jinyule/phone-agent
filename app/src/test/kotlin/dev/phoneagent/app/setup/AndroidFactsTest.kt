package dev.phoneagent.app.setup

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import dev.phoneagent.app.adb.pairingRecordOf
import dev.phoneagent.app.service.AgentAccessibilityService
import dev.phoneagent.core.adb.ConnectFailure
import dev.phoneagent.core.adb.ConnectResult
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.core.adb.PortSearchResult
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AndroidFactsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val resolver = app.contentResolver
    private val helper = FakeHelperPort()
    private val reports = MutableStateFlow<LaunchReport?>(null)
    private val rounds = MutableStateFlow(0L)
    private val accessibility = MutableStateFlow<Any?>(null)
    private val unpairing = MutableStateFlow<UnpairStage?>(null)
    private val keyLeft = MutableStateFlow(false)
    private val auto = MutableStateFlow(AutoSetupState(agreed = false))
    private val config = SetupConfig(wifiAnswerMs = 1_000)
    private val facts =
        AndroidFacts(
            app,
            lazyOf(helper),
            reports,
            rounds,
            accessibility,
            idlePairing(),
            lazyOf(auto),
            noSurfaces(),
            config,
            lazyOf(unpairing),
            lazyOf(keyLeft),
        )
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val ours = "${app.packageName}/${AgentAccessibilityService::class.java.name}"
    private val watchedUris =
        listOf(
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            Settings.Global.getUriFor(WirelessDebuggingSetting.NAME),
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
        )

    /** How many changes [watch] collected so far. */
    private var changes = 0

    /** Collects [AndroidFacts.changes] for the rest of the test, counting them in [changes]. */
    private fun TestScope.watch() {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { facts.changes.collect { changes++ } }
    }

    @Test
    fun `making one reaches neither the helper nor the background screens, reading does`() {
        val later = lazy<HelperLauncher.Helper> { helper }
        val screens = lazy<SurfaceManager?> { null }
        val made =
            AndroidFacts(
                app,
                later,
                reports,
                rounds,
                accessibility,
                idlePairing(),
                noAutoSetup(),
                screens,
                config,
                notUnpairing(),
                noKeyLeft(),
            )
        assertFalse(later.isInitialized() || screens.isInitialized())
        made.read()
        assertTrue(later.isInitialized() && screens.isInitialized())
    }

    @Test
    fun `a phone with nothing set up reads so`() {
        assertEquals(
            SetupFacts(
                sdk = Build.VERSION.SDK_INT,
                wifi = null,
                // Nothing failed to watch: the system's answer is awaited.
                wifiPending = true,
                developerOptions = DeveloperOptionsRead.OFF,
                wirelessDebugging = null,
                notPaired = NotPairedReason.NEVER_PAIRED,
                pairing = PairingState.IDLE,
                unpairing = null,
                keyLeft = false,
                // Robolectric lets an app notify by default; no pairing notification was posted yet.
                notificationsOn = true,
                pairingChannelQuiet = false,
                pairingChannelOff = false,
                notificationsAsked = false,
                refusals = 0,
                helperConnected = false,
                launch = null,
                launchesStopped = false,
                permissionGranted = false,
                autoSetupAgreed = false,
                stopUnsaved = false,
                grant = null,
                accessibilityListed = false,
                accessibilityConnected = false,
                accessibilitySwitch = null,
                accessibilityRepair = null,
                capability = null,
                probeLate = false,
            ),
            facts.read(),
        )
    }

    @Test
    fun `each fact is read from where it is kept`() {
        Settings.Global.putInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
        Settings.Global.putInt(resolver, WirelessDebuggingSetting.NAME, 0)
        pairingRecordOf(app).pairingEnded(PairingResult.Paired(PairedDevice("guid")), "fingerprint")
        pairingRecordOf(app).stopLaunches()
        helper.set(FakeHelperPort.connected())
        val launch = LaunchReport(LaunchKind.NO_HANDOFF, 1, 2, 3)
        reports.value = launch
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.other/.S:$ours")
        accessibility.value = Any()
        unpairing.value = UnpairStage.FAILED
        keyLeft.value = true
        auto.value = AutoSetupState(agreed = false, stopUnsaved = true)
        val read = facts.read()
        assertRows(
            listOf(
                Triple("developer options", read.developerOptions, DeveloperOptionsRead.ON),
                Triple("wireless debugging", read.wirelessDebugging, false),
                Triple("paired", read.notPaired, null),
                Triple("unpairing", read.unpairing, UnpairStage.FAILED),
                Triple("key left", read.keyLeft, true),
                Triple("helper", read.helperConnected, true),
                Triple("launch", read.launch, launch),
                Triple("launches stopped", read.launchesStopped, true),
                Triple("stop unsaved", read.stopUnsaved, true),
                Triple("permission", read.permissionGranted, true),
                Triple("listed", read.accessibilityListed, true),
                Triple("connected", read.accessibilityConnected, true),
            ),
        )
        Settings.Global.putInt(resolver, WirelessDebuggingSetting.NAME, 1)
        assertEquals(true, facts.read().wirelessDebugging)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun `wireless debugging on makes developer options read on only from Android 17`() {
        Settings.Global.putInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
        Settings.Global.putInt(resolver, WirelessDebuggingSetting.NAME, 1)
        assertEquals(
            "the master switch reads off below Android 17",
            DeveloperOptionsRead.OFF,
            facts.read().developerOptions,
        )
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", REDACTING_SDK)
        try {
            assertEquals(DeveloperOptionsRead.ON, facts.read().developerOptions)
            Settings.Global.putInt(resolver, WirelessDebuggingSetting.NAME, 0)
            assertEquals(DeveloperOptionsRead.UNKNOWN, facts.read().developerOptions)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }

    @Test
    fun `the agreement and the switch are read, and the grant only for the helper connected now`() {
        fun read(
            grant: GrantMark?,
            connected: Int?,
        ): Pair<Boolean, GrantStage?> {
            auto.value = AutoSetupState(agreed = true, grant)
            helper.set(connected?.let { FakeHelperPort.connected(it) } ?: FakeHelperPort.died(PID))
            return facts.read().let { it.autoSetupAgreed to it.grant }
        }
        val failed = GrantMark(PID, GrantStage.FAILED)
        assertRows(
            listOf(
                Triple("this helper's", read(failed, PID), true to GrantStage.FAILED),
                Triple("another helper's", read(failed, PID + 1), true to null),
                Triple("no helper", read(failed, null), true to null),
                Triple("none asked", read(null, PID), true to null),
            ),
        )
        auto.value = AutoSetupState(agreed = false, accessibility = SwitchStage.NOT_BOUND, repair = RepairStage.STUCK)
        assertEquals(
            Triple(false, SwitchStage.NOT_BOUND, RepairStage.STUCK),
            facts.read().let { Triple(it.autoSetupAgreed, it.accessibilitySwitch, it.accessibilityRepair) },
        )
    }

    @Test
    fun `whether notifications show, and the pairing channel's importance, are read from the system`() {
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(facts.read().notificationsOn)
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(facts.read().notificationsOn)
        val none = facts.read()
        assertEquals("no channel yet", false to false, none.pairingChannelQuiet to none.pairingChannelOff)
        manager.createNotificationChannel(
            NotificationChannel(PairingNotifier.CHANNEL, "pairing", NotificationManager.IMPORTANCE_HIGH),
        )
        val channel = checkNotNull(manager.getNotificationChannel(PairingNotifier.CHANNEL))
        // Quiet, then off (turned off is not quiet: it shows nothing).
        val rows =
            listOf(
                NotificationManager.IMPORTANCE_HIGH to (false to false),
                NotificationManager.IMPORTANCE_MAX to (false to false),
                NotificationManager.IMPORTANCE_DEFAULT to (true to false),
                NotificationManager.IMPORTANCE_LOW to (true to false),
                NotificationManager.IMPORTANCE_MIN to (true to false),
                NotificationManager.IMPORTANCE_NONE to (false to true),
            ).map { (importance, want) ->
                // As the user sets it: the app cannot lower its own channel.
                channel.importance = importance
                val read = facts.read()
                Triple("importance $importance", read.pairingChannelQuiet to read.pairingChannelOff, want)
            }
        assertRows(rows)
    }

    @Test
    fun `that the setup page had the system ask for notifications is read from the setup's preferences`() {
        assertFalse("none there: never asked", facts.read().notificationsAsked)
        // The key the setup page writes, written the way the page writes it.
        setupPrefs(app).edit(commit = true) { putBoolean("notifications_asked", true) }
        assertTrue(facts.read().notificationsAsked)
    }

    @Test
    fun `the launches are read from memory, as they are now`() {
        val launch = LaunchReport(LaunchKind.NO_HANDOFF, 1, 2, 3)
        reports.value = launch
        rounds.value = 4
        assertEquals(LaunchMark(launch, 4), facts.launches())
    }

    @Test
    fun `the refusals on record are read`() {
        val record = pairingRecordOf(app)
        record.pairingEnded(PairingResult.Paired(PairedDevice("guid")), "fingerprint")
        val refused =
            PortSearchResult.Failed(
                ConnectResult.Failed(ConnectFailure.UNAUTHORIZED, "refused"),
                emptyList(),
                null,
            )
        record.searchEnded(refused)
        record.searchEnded(refused)
        assertEquals(2, facts.read().refusals)
    }

    @Test
    fun `our service counts while listed, also with accessibility_enabled cleared by the system`() {
        fun listed(
            enabled: Int,
            services: String,
        ): Boolean {
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, enabled)
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services)
            return facts.read().accessibilityListed
        }
        assertRows(
            listOf(
                Triple("on, listed", listed(1, ours), true),
                // Crashed: the system cleared it, ours is still the user's choice.
                Triple("cleared, listed", listed(0, ours), true),
                Triple("on, another service", listed(1, "com.other/.S"), false),
                Triple("cleared, another service", listed(0, "com.other/.S"), false),
            ),
        )
    }

    @Test
    fun `every watched setting reports a change`() =
        runTest {
            watch()
            assertRows(
                watchedUris.map { uri ->
                    val before = changes
                    resolver.notifyChange(uri, null)
                    runCurrent()
                    Triple("$uri", changes - before, 1)
                },
            )
        }

    @Test
    fun `the helper, the launches, accessibility, the unpairing and the automatic steps report a change`() =
        runTest {
            watch()
            runCurrent()
            val rows =
                listOf<Pair<String, () -> Unit>>(
                    "helper" to { helper.set(FakeHelperPort.connected()) },
                    "launch" to { reports.value = LaunchReport(LaunchKind.NO_HANDOFF, 1, 1, 0) },
                    "round" to { rounds.value = 1 },
                    "accessibility" to { accessibility.value = Any() },
                    "unpairing" to { unpairing.value = UnpairStage.UNPAIRING },
                    "key left" to { keyLeft.value = true },
                    "agreed" to { auto.value = AutoSetupState(agreed = true) },
                    "grant" to { auto.value = AutoSetupState(true, GrantMark(PID, GrantStage.GRANTING)) },
                ).map { (label, change) ->
                    val before = changes
                    change()
                    runCurrent()
                    Triple(label, changes - before, 1)
                }
            assertRows(rows)
        }

    @Test
    fun `Wi-Fi is unknown until the system answered, and any Wi-Fi network counts`() =
        runTest {
            watch()
            runCurrent()
            assertNull(facts.read().wifi)
            advanceTimeBy(config.wifiAnswerMs - 1)
            runCurrent()
            assertNull(facts.read().wifi)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(false, facts.read().wifi)
            val network = ShadowNetwork.newInstance(7)
            val callbacks = shadowOf(connectivity).networkCallbacks
            assertEquals(1, callbacks.size)
            callbacks.single().onAvailable(network)
            assertEquals(true, facts.read().wifi)
            callbacks.single().onLost(network)
            assertEquals(false, facts.read().wifi)
        }

    @Test
    fun `a Wi-Fi network that answers first makes it known at once`() =
        runTest {
            watch()
            runCurrent()
            shadowOf(connectivity).networkCallbacks.single().onAvailable(ShadowNetwork.newInstance(3))
            assertEquals(true, facts.read().wifi)
        }

    @Test
    fun `the Wi-Fi request is for any Wi-Fi network, also one without internet`() {
        assertTrue(WIFI_REQUEST.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(WIFI_REQUEST.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
    }

    @Test
    fun `nothing stays registered once nobody watches, and Wi-Fi is unknown again`() =
        runTest {
            val watcher = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { facts.changes.collect {} }
            runCurrent()
            shadowOf(connectivity).networkCallbacks.single().onAvailable(ShadowNetwork.newInstance(3))
            val observers = { watchedUris.sumOf { shadowOf(resolver).getContentObservers(it).size } }
            assertEquals(1, helper.listeners.size)
            assertEquals(watchedUris.size, observers())
            watcher.cancel()
            runCurrent()
            assertRows(
                listOf(
                    Triple("network callbacks", shadowOf(connectivity).networkCallbacks.size, 0),
                    Triple("helper listeners", helper.listeners.size, 0),
                    Triple("observers", observers(), 0),
                    Triple("wifi", facts.read().wifi, null),
                ),
            )
        }

    @Test
    fun `the background screens' capability is read as it is now, and each change of it is reported`() =
        runTest {
            val screen = MutableStateFlow<SurfaceCapability>(SurfaceCapability.Unknown)
            val withScreens = factsOver(screen)
            var seen = 0
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { withScreens.changes.collect { seen++ } }
            runCurrent()
            val first = withScreens.read().capability
            val before = seen
            screen.value = SurfaceCapability.Available(concurrentTasks = false)
            runCurrent()

            assertEquals(SurfaceCapability.Unknown, first)
            assertEquals(1, seen - before)
            assertEquals(SurfaceCapability.Available(concurrentTasks = false), withScreens.read().capability)
        }

    @Test
    fun `a check of the background screens is late once it took longer than its wait, and each one anew`() =
        runTest {
            val screen = MutableStateFlow<SurfaceCapability>(SurfaceCapability.Unknown)
            val withScreens = factsOver(screen)
            var seen = 0
            val watcher =
                backgroundScope.launch(
                    UnconfinedTestDispatcher(testScheduler),
                ) { withScreens.changes.collect { seen++ } }
            advanceTimeBy(config.probeWaitMs)
            val before = withScreens.read().probeLate to seen
            runCurrent()
            val after = withScreens.read().probeLate to seen - before.second
            screen.value = SurfaceCapability.Available(concurrentTasks = false)
            runCurrent()
            val ended = withScreens.read().probeLate
            val told = seen
            advanceTimeBy(config.probeWaitMs + 1)
            val stays = withScreens.read().probeLate to seen - told
            screen.value = SurfaceCapability.Unknown
            advanceTimeBy(config.probeWaitMs)
            val anew = withScreens.read().probeLate
            runCurrent()
            val lateAgain = withScreens.read().probeLate
            watcher.cancel()
            runCurrent()

            assertRows(
                listOf(
                    Triple("until the wait is over", before.first, false),
                    Triple("once it is", after, true to 1),
                    Triple("with a result", ended, false),
                    Triple("a wait after the result", stays, false to 0),
                    Triple("the next check, until its own wait is over", anew, false),
                    Triple("the next check, once it is", lateAgain, true),
                    Triple("while nothing watches", withScreens.read().probeLate, false),
                ),
            )
        }

    /** The facts with [screen] as the background screens' capability. */
    private fun factsOver(screen: StateFlow<SurfaceCapability>) =
        AndroidFacts(
            app,
            lazyOf(helper),
            reports,
            rounds,
            accessibility,
            idlePairing(),
            lazyOf(auto),
            lazyOf(CapabilityOnly(screen)),
            config,
            notUnpairing(),
            noKeyLeft(),
        )

    @Test
    fun `the version code is the installed package's`() {
        val installed = app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        assertEquals(installed.longVersionCode, versionCode(app as Context))
    }
}

/** Background screens whose [capability] is all the facts read; nothing else is asked of them. */
private class CapabilityOnly(
    override val capability: StateFlow<SurfaceCapability>,
) : SurfaceManager {
    override suspend fun agentDisplay(task: TaskId): SurfaceAllocation = error("not asked")

    override suspend fun release(task: TaskId): Unit = error("not asked")

    override suspend fun handToUser(
        task: TaskId,
        kind: HandoffKind,
    ): HandoffTicket = error("not asked")

    override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef = error("not asked")
}

private const val PID = 4_321
