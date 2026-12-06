package dev.phoneagent.app.setup

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.AndroidRuntimeException
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.app.service.AgentAccessibility
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import java.lang.reflect.InvocationTargetException
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class SettingsLinksTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    /** The setup screens open the settings from their activity. */
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    /** The helper the arrivals are read from. */
    private val helper = FakeHelperCore(pid = HELPER_PID)

    /** [activity] whose starts throw what [fail] makes of the intent, if anything; records each start's action. */
    private class Starts(
        base: Activity,
        private val fail: (Intent) -> RuntimeException?,
    ) : ContextWrapper(base) {
        val tried = mutableListOf<String?>()

        override fun startActivity(intent: Intent) {
            tried += intent.action
            fail(intent)?.let { throw it }
        }
    }

    /**
     * A wrapper whose base is set after it is made, so that two can wrap each other. Its base is
     * read at most [READS] times; one read more throws [LoopNotLeft], so a lookup that keeps going
     * round fails here instead of running on.
     */
    private class Looped : ContextWrapper(null) {
        var reads = 0
            private set

        fun wrap(base: Context) = attachBaseContext(base)

        override fun getBaseContext(): Context {
            reads++
            if (reads > READS) throw LoopNotLeft()
            return super.getBaseContext()
        }
    }

    private class LoopNotLeft : IllegalStateException("the lookup went round the loop of wrappers")

    /** A wrapper that equals every other one, as a ContextWrapper subclass may. */
    private class AllEqual(
        base: Context,
    ) : ContextWrapper(base) {
        override fun equals(other: Any?): Boolean = other is AllEqual

        override fun hashCode(): Int = 0
    }

    @After
    fun disconnect() {
        AgentAccessibility.host.value?.let(AgentAccessibility::detach)
    }

    @Test
    fun `each action opens its settings page, and a retry opens none`() {
        val rows =
            SetupAction.entries.map { action ->
                val intent = SettingsLinks.intentFor(action, PACKAGE)
                Triple("$action", intent?.let { it.action to it.data }, PAGES[action])
            }
        assertRows(rows)
    }

    @Test
    fun `the developer options are asked to highlight wireless debugging, also to pair and to pair again`() {
        val pairs = listOf(SetupAction.START_PAIRING, SetupAction.RE_PAIR, SetupAction.PAIR_IN_APP)
        val rows =
            (listOf(SetupAction.OPEN_DEVELOPER_OPTIONS) + pairs).map { action ->
                val intent = SettingsLinks.intentFor(action, PACKAGE)!!
                val shown: Bundle? = intent.getBundleExtra(SettingsLinks.SHOW_FRAGMENT_ARGS)
                Triple(
                    "$action",
                    listOf(
                        intent.getStringExtra(SettingsLinks.FRAGMENT_ARGS_KEY),
                        shown?.getString(SettingsLinks.FRAGMENT_ARGS_KEY),
                    ),
                    listOf("toggle_adb_wireless", "toggle_adb_wireless"),
                )
            }
        assertRows(rows)
        assertEquals(":settings:fragment_args_key", SettingsLinks.FRAGMENT_ARGS_KEY)
        assertEquals(":settings:show_fragment_args", SettingsLinks.SHOW_FRAGMENT_ARGS)
    }

    @Test
    fun `opening from a context that is no activity, nor wraps one, is a caller's bug and fails loudly`() {
        handles(Settings.ACTION_WIFI_SETTINGS)
        handles(Settings.ACTION_SETTINGS)
        val rows =
            listOf(
                "application" to app,
                "wrapped application" to ContextWrapper(ContextWrapper(app)),
                "wrapper of nothing" to ContextWrapper(null),
            ).map { (label, context) ->
                val thrown =
                    runCatching {
                        SettingsLinks.open(
                            context,
                            SetupAction.OPEN_WIFI_SETTINGS,
                        )
                    }.exceptionOrNull()
                Triple(label, thrown?.javaClass, IllegalArgumentException::class.java)
            }
        assertRows(rows)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(emptyList<String>(), ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg })
    }

    @Test
    fun `wrappers that wrap each other in a loop are no activity either, and the lookup ends`() {
        handles(Settings.ACTION_WIFI_SETTINGS)
        val first = Looped()
        val second = Looped()
        first.wrap(second)
        second.wrap(first)
        val thrown = runCatching { SettingsLinks.open(first, SetupAction.OPEN_WIFI_SETTINGS) }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class.java, thrown?.javaClass)
        assertEquals(listOf(1, 1), listOf(first.reads, second.reads))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `wrappers that equal each other are still told apart, and the activity under them opens`() {
        handles(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        assertTrue(SettingsLinks.open(AllEqual(AllEqual(activity)), SetupAction.OPEN_ACCESSIBILITY_SETTINGS))
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
    }

    @Test
    fun `an activity in wrappers opens its pages as the activity does`() {
        handles(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        assertTrue(
            SettingsLinks.open(ContextWrapper(ContextWrapper(activity)), SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
        )
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
    }

    @Test
    fun `the notification settings are this app's, and the channel's are the pairing channel's`() {
        val app = SettingsLinks.intentFor(SetupAction.OPEN_NOTIFICATION_SETTINGS, PACKAGE)!!
        val channel = SettingsLinks.intentFor(SetupAction.OPEN_CHANNEL_SETTINGS, PACKAGE)!!
        assertRows(
            listOf(
                Triple("app's package", app.getStringExtra(Settings.EXTRA_APP_PACKAGE), PACKAGE),
                Triple("channel's package", channel.getStringExtra(Settings.EXTRA_APP_PACKAGE), PACKAGE),
                Triple("channel", channel.getStringExtra(Settings.EXTRA_CHANNEL_ID), "pairing"),
            ),
        )
    }

    @Test
    fun `a page this phone has opens as it is`() {
        handles(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        assertTrue(SettingsLinks.open(activity, SetupAction.OPEN_ACCESSIBILITY_SETTINGS))
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
    }

    @Test
    fun `a page this phone lacks opens the settings home instead`() {
        handles(Settings.ACTION_SETTINGS)
        assertTrue(SettingsLinks.open(activity, SetupAction.OPEN_DEVELOPER_OPTIONS))
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_SETTINGS, started.action)
        assertNull(started.extras)
    }

    @Test
    fun `a page that resolves but is gone when started opens the settings home instead`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS)
        val starts = Starts(activity) { if (it.action == DEVELOPMENT) ActivityNotFoundException("gone") else null }
        assertTrue(SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS))
        assertEquals(listOf(DEVELOPMENT, Settings.ACTION_SETTINGS), starts.tried)
    }

    @Test
    fun `a page the system does not let this app start opens the settings home instead`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS)
        val starts = Starts(activity) { if (it.action == DEVELOPMENT) SecurityException("not exported") else null }
        assertTrue(SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS))
        assertEquals(listOf(DEVELOPMENT, Settings.ACTION_SETTINGS), starts.tried)
    }

    @Test
    fun `when the settings home fails to start too, nothing opened`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS)
        val starts =
            Starts(activity) {
                if (it.action == DEVELOPMENT) SecurityException("not exported") else ActivityNotFoundException("gone")
            }
        assertFalse(SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS))
        assertEquals(listOf(DEVELOPMENT, Settings.ACTION_SETTINGS), starts.tried)
    }

    @Test
    fun `a page the system cancels opens the settings home instead, and only the failure's class is logged`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS)
        val starts = Starts(activity) { if (it.action == DEVELOPMENT) canceled(it) else null }
        assertTrue(SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS))
        assertEquals(listOf(DEVELOPMENT, Settings.ACTION_SETTINGS), starts.tried)
        val logged = ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg to it.throwable }
        assertEquals(
            listOf(
                "did not open $DEVELOPMENT for OPEN_DEVELOPER_OPTIONS: ${AndroidRuntimeException::class.java.name}" to
                    null,
            ),
            logged,
        )
    }

    @Test
    fun `when the system cancels the settings home too, nothing opened`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS)
        val starts = Starts(activity) { canceled(it) }
        assertFalse(SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS))
        assertEquals(listOf(DEVELOPMENT, Settings.ACTION_SETTINGS), starts.tried)
    }

    @Test
    fun `without even a settings home nothing opens, and nothing breaks`() {
        shadowOf(app).checkActivities(true)
        assertFalse(SettingsLinks.open(activity, SetupAction.OPEN_WIFI_SETTINGS))
        assertNull(shadowOf(activity).nextStartedActivity)
        val logged = ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg }
        assertEquals(listOf("cannot open ${Settings.ACTION_SETTINGS} for OPEN_WIFI_SETTINGS"), logged)
    }

    @Test
    fun `a retry opens nothing`() {
        handles(Settings.ACTION_SETTINGS)
        assertTrue(SettingsLinks.open(activity, SetupAction.RETRY_LAUNCH))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `a page opened is told to the accessibility service as this app's start for the user, timed before it`() {
        handles(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        val host = connected()
        val before = SystemClock.uptimeMillis()
        // The page comes up while its start runs: a start timed after it returned would not cover it.
        val starts =
            Starts(activity) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(START_MS))
                null
            }
        assertTrue(SettingsLinks.open(starts, SetupAction.OPEN_ACCESSIBILITY_SETTINGS))
        assertTrue(host.vouchesFor(SETTINGS, before + START_MS / 2, seq = 0))
    }

    @Test
    fun `a start that fails is taken back, and the settings home opened instead is told in its place`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS, owner = HOME)
        val failures: List<Pair<String, (Intent) -> RuntimeException>> =
            listOf(
                "gone" to { _ -> ActivityNotFoundException("gone") },
                "refused" to { _ -> SecurityException("not exported") },
                "canceled" to { intent -> canceled(intent) },
            )
        val rows =
            failures.flatMap { (label, failure) ->
                val host = connected()
                val at = SystemClock.uptimeMillis()
                val starts = Starts(activity) { if (it.action == DEVELOPMENT) failure(it) else null }
                listOf(
                    Triple("$label: opened", SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS), true),
                    Triple("$label: the page", host.vouchesFor(SETTINGS, at, seq = 0), false),
                    Triple("$label: the settings home", host.vouchesFor(HOME, at, seq = 1), true),
                )
            }
        assertRows(rows)
    }

    @Test
    fun `when the settings home fails to start too, neither start is left told`() {
        handles(DEVELOPMENT)
        handles(Settings.ACTION_SETTINGS, owner = HOME)
        val host = connected()
        val at = SystemClock.uptimeMillis()
        val starts = Starts(activity) { SecurityException("not exported") }
        assertFalse(SettingsLinks.open(starts, SetupAction.OPEN_DEVELOPER_OPTIONS))
        assertEquals(listOf(false, false), listOf(host.vouchesFor(SETTINGS, at, 0), host.vouchesFor(HOME, at, 1)))
    }

    @Test
    fun `with no accessibility service connected the page still opens, and one gone by then is told nothing`() {
        handles(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        val gone = connected()
        AgentAccessibility.detach(gone)
        val at = SystemClock.uptimeMillis()
        assertTrue(SettingsLinks.open(activity, SetupAction.OPEN_ACCESSIBILITY_SETTINGS))
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        assertFalse(gone.vouchesFor(SETTINGS, at, seq = 0))
    }

    @Test
    fun `with a service connected but no app for the page nor the settings home, nothing breaks`() {
        shadowOf(app).checkActivities(true)
        connected()
        assertFalse(SettingsLinks.open(activity, SetupAction.OPEN_WIFI_SETTINGS))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    /** A new accessibility service connection, in place of any before it. */
    private fun connected(): FakeHost {
        AgentAccessibility.host.value?.let(AgentAccessibility::detach)
        return FakeHost().also(AgentAccessibility::attach)
    }

    /**
     * Whether this host takes an arrival of [app] at [at] (the helper's [seq]-th) for one of this
     * app's starts for the user, as a watch of the main display asks.
     */
    private fun FakeHost.vouchesFor(
        app: String,
        at: Long,
        seq: Long,
    ): Boolean {
        val arrival =
            MainArrival(
                1,
                app,
                0,
                at = at,
                from = SpillJudge.NEW,
                sameTask = false,
                standard = true,
                now = 0,
                seq = seq,
            )
        return userTaps.launchedForUser(arrival, helper, SurfaceConfig().ownLaunchValidMs)
    }

    /**
     * What the framework makes of a start the system cancelled (ActivityManager.START_CANCELED):
     * Instrumentation's own conversion of the result.
     */
    private fun canceled(intent: Intent): RuntimeException {
        val check =
            Instrumentation::class.java.getDeclaredMethod(
                "checkStartActivityResult",
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        try {
            check.invoke(null, START_CANCELED, intent)
        } catch (thrown: InvocationTargetException) {
            // The conversion throws; that is what a start would.
            return thrown.targetException as? RuntimeException ?: throw thrown
        }
        error("START_CANCELED threw nothing")
    }

    /** Makes this phone have an activity for [action], in the app [owner]. */
    private fun handles(
        action: String,
        owner: String = SETTINGS,
    ) {
        val component = ComponentName(owner, "$owner.Page$action")
        val packages = shadowOf(app.packageManager)
        packages.addActivityIfNotPresent(component)
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) },
        )
    }

    private companion object {
        const val PACKAGE = "dev.phoneagent.test"
        const val DEVELOPMENT = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS

        /** The app [handles] puts the pages in by default. */
        const val SETTINGS = "com.android.settings"

        /** Another app with a settings home, told apart from [SETTINGS]. */
        const val HOME = "com.example.home"

        /** How long a start takes, where its time matters: well within the time an own start holds. */
        const val START_MS = 500L

        /** The helper that numbered the arrivals. */
        const val HELPER_PID = 4242

        /** ActivityManager.START_CANCELED, which apps cannot name. */
        const val START_CANCELED = -96

        /** How often [Looped] lets its base be read: more than any lookup that ends needs. */
        const val READS = 8

        val PAGES: Map<SetupAction, Pair<String, Uri?>?> =
            mapOf(
                SetupAction.START_PAIRING to (Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to null),
                SetupAction.RE_PAIR to (Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to null),
                SetupAction.PAIR_IN_APP to (Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to null),
                SetupAction.OPEN_WIFI_SETTINGS to (Settings.ACTION_WIFI_SETTINGS to null),
                SetupAction.OPEN_DEVICE_INFO to (Settings.ACTION_DEVICE_INFO_SETTINGS to null),
                SetupAction.OPEN_DEVELOPER_OPTIONS to (Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to null),
                SetupAction.OPEN_NOTIFICATION_SETTINGS to (Settings.ACTION_APP_NOTIFICATION_SETTINGS to null),
                SetupAction.OPEN_CHANNEL_SETTINGS to (Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS to null),
                SetupAction.OPEN_ACCESSIBILITY_SETTINGS to (Settings.ACTION_ACCESSIBILITY_SETTINGS to null),
                SetupAction.OPEN_APP_INFO to
                    (Settings.ACTION_APPLICATION_DETAILS_SETTINGS to Uri.parse("package:$PACKAGE")),
                SetupAction.RETRY_LAUNCH to null,
                SetupAction.COPY_DIAGNOSTICS to null,
                SetupAction.START_AUTO_SETUP to null,
                SetupAction.REOPEN_ACCESSIBILITY to null,
                SetupAction.REPROBE to null,
            )
    }
}
