package dev.phoneagent.app.ui.setup

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Settings
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import dev.phoneagent.app.setup.AutoSetupActions
import dev.phoneagent.app.setup.DeveloperOptionsRead
import dev.phoneagent.app.setup.FactSource
import dev.phoneagent.app.setup.LaunchMark
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.PairingActions
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.PairingStage
import dev.phoneagent.app.setup.PairingState
import dev.phoneagent.app.setup.REDACTING_SDK
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupMonitor
import dev.phoneagent.app.setup.SetupStep
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executor

/** The settings app that has About phone in these cells. */
private const val SETTINGS_APP = "com.android.settings"

/**
 * Pairing is done in wireless debugging, in the developer options: with them off, the system closes
 * their page as soon as it opens. Every way to them on the setup page (pair, pair again, "open
 * wireless debugging" and "open developer options") reads whether they are on as it is tapped, the
 * facts on the page being maybe older: off, it starts nothing and opens nothing, and a dialog says
 * to turn them on, with About phone to do it in. From Android 17, the master switch may be hidden:
 * wireless debugging on also reads them on, otherwise 0 is unknown. The dialog says so, and its
 * "continue" does what was tapped.
 */
@RunWith(AndroidJUnit4::class)
class DeveloperOptionsFirstTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private class FakeSource(
        var facts: SetupFacts,
    ) : FactSource {
        override fun read(): SetupFacts = facts

        override fun launches(): LaunchMark = LaunchMark(facts.launch, 0)

        override val changes: Flow<Unit> = MutableSharedFlow()
    }

    /** What the page asked of the pairing, but coming back to the page, in order. */
    private class FakePairing : PairingActions {
        val asked = mutableListOf<String>()

        override fun start() {
            asked += "start"
        }

        override fun withoutNotifications() {
            asked += "without notifications"
        }

        override fun touch() {
            // Coming back to the page: nothing to tell.
        }

        override fun submit(
            code: PairingDigits,
            port: Int?,
        ) {
            asked += "submit"
        }
    }

    private val source = FakeSource(NO_HELPER)
    private val pairing = FakePairing()

    private val viewModel: SetupViewModel =
        SetupViewModel(
            { scope ->
                val inline = Executor(Runnable::run).asCoroutineDispatcher()
                SetupMonitor(source, scope, inline, SetupConfig(), {}, { "diagnostics" })
            },
            { pairing },
            {
                object : AutoSetupActions {
                    override fun agree() = Unit

                    override fun reopen() = Unit

                    override fun reprobe() = Unit

                    override fun withdraw() = Unit
                }
            },
            {},
            {},
        )

    @Before
    fun aboutPhoneOpens() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val component = ComponentName(SETTINGS_APP, "$SETTINGS_APP.DeviceInfo")
        val packages = shadowOf(app.packageManager)
        packages.addActivityIfNotPresent(component)
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(Settings.ACTION_DEVICE_INFO_SETTINGS).apply { addCategory(Intent.CATEGORY_DEFAULT) },
        )
    }

    /** The developer options as the system has them now, whatever the facts on the page say. */
    private fun developerOptions(on: Boolean) {
        Settings.Global.putInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, if (on) 1 else 0)
    }

    /** The page over [facts], the facts read before the developer options changed; taps [tag]. */
    private fun tap(
        facts: SetupFacts,
        tag: String,
    ) {
        source.facts = facts
        compose.setContent { SetupDestination(viewModel) }
        compose.waitForIdle()
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
    }

    /** The dialog shows, without "continue", nothing started or opened; its button opens About phone, and it goes. */
    private fun assertTurnOnFirst(title: String = "Turn on developer options first") {
        compose.onNodeWithText(title).assertExists()
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertExists()
        compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_CONTINUE).assertDoesNotExist()
        assertEquals("no search, no notification", emptyList<String>(), pairing.asked)
        assertNull("nothing opened", shadowOf(app).nextStartedActivity)
        compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_OPEN).performClick()
        compose.waitForIdle()
        assertEquals(Settings.ACTION_DEVICE_INFO_SETTINGS, shadowOf(app).nextStartedActivity.action)
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertDoesNotExist()
        assertEquals(emptyList<String>(), pairing.asked)
    }

    /** Runs [block] on Android 17, where the system may give the app 0 whatever they are. */
    private fun onAndroid17(block: () -> Unit) {
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", REDACTING_SDK)
        try {
            block()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }

    /**
     * On Android 17, the developer options reading 0 and wireless debugging not on, [tag] over
     * [facts] says it cannot tell, and does nothing; "continue" does what [tag] does: [asked] of
     * the pairing, and the developer options open (the settings home standing for them).
     */
    private fun assertContinues(
        facts: SetupFacts,
        tag: String,
        asked: List<String>,
        title: String = "Check developer options",
    ) {
        developerOptions(on = false)
        onAndroid17 {
            tap(facts, tag)
            compose.onNodeWithText(title).assertExists()
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertExists()
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertDoesNotExist()
            assertEquals("nothing before continue", emptyList<String>(), pairing.asked)
            assertNull("nothing opened before continue", shadowOf(app).nextStartedActivity)
            compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_CONTINUE).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertDoesNotExist()
            assertEquals(asked, pairing.asked)
            assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        }
    }

    private val notPaired = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)

    @Test
    fun `pair with the developer options turned off since asks to turn them on first`() {
        developerOptions(on = false)
        tap(notPaired, SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING))
        assertTurnOnFirst()
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `the dialog for developer options off asks to turn them on in Chinese`() {
        developerOptions(on = false)
        tap(notPaired, SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING))
        assertTurnOnFirst("请先打开开发者选项")
    }

    @Test
    fun `pair again with the developer options off asks to turn them on first`() {
        developerOptions(on = false)
        tap(SET_UP, SetupTags.page(SetupAction.RE_PAIR))
        assertTurnOnFirst()
    }

    @Test
    fun `open wireless debugging with the developer options off asks to turn them on first`() {
        developerOptions(on = false)
        val without =
            notPaired.copy(
                notificationsOn = false,
                pairing = PairingState(PairingStage.IDLE, null, withoutNotifications = true),
            )
        tap(without, SetupTags.action(SetupStep.PAIRING, SetupAction.PAIR_IN_APP))
        assertTurnOnFirst()
    }

    @Test
    fun `open developer options with them off asks to turn them on first`() {
        developerOptions(on = false)
        val open = SetupTags.action(SetupStep.WIRELESS_DEBUGGING, SetupAction.OPEN_DEVELOPER_OPTIONS)
        tap(NO_HELPER.copy(wirelessDebugging = false), open)
        assertTurnOnFirst()
    }

    @Test
    fun `cancel in the dialog opens nothing and pairs not`() {
        developerOptions(on = false)
        tap(notPaired, SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING))
        compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_CANCEL).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertDoesNotExist()
        assertEquals(emptyList<String>(), pairing.asked)
        assertNull("nothing opened", shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `pair with the developer options turned on since pairs as usual`() {
        developerOptions(on = true)
        tap(
            notPaired.copy(developerOptions = DeveloperOptionsRead.OFF),
            SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING),
        )
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertDoesNotExist()
        assertEquals(listOf("start"), pairing.asked)
        // Robolectric resolves no developer options page: the settings home stands for it.
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `on Android 17, pair with the master switch reading off and wireless debugging on pairs as usual`() {
        developerOptions(on = false)
        Settings.Global.putInt(app.contentResolver, WirelessDebuggingSetting.NAME, 1)
        val pair = SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING)
        onAndroid17 {
            tap(notPaired.copy(developerOptions = DeveloperOptionsRead.OFF, wirelessDebugging = true), pair)
            compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_OPEN).assertDoesNotExist()
            assertEquals(listOf("start"), pairing.asked)
            assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun `on Android 16, pair with the master switch off and wireless debugging still on asks to turn them on`() {
        developerOptions(on = false)
        Settings.Global.putInt(app.contentResolver, WirelessDebuggingSetting.NAME, 1)
        tap(notPaired, SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING))
        assertTurnOnFirst()
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertDoesNotExist()
    }

    @Test
    fun `on Android 17, pair with them reading off says it cannot tell, and continue pairs`() {
        assertContinues(notPaired, SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING), listOf("start"))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `the dialog for unknown developer options asks to check them in Chinese`() {
        assertContinues(
            notPaired,
            SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING),
            listOf("start"),
            title = "检查开发者选项",
        )
    }

    @Test
    fun `on Android 17, pair again with them reading off says it cannot tell, and continue pairs again`() {
        assertContinues(SET_UP, SetupTags.page(SetupAction.RE_PAIR), listOf("start"))
    }

    @Test
    fun `on Android 17, open wireless debugging with them reading off says it cannot tell, and continue opens it`() {
        val without =
            notPaired.copy(
                notificationsOn = false,
                pairing = PairingState(PairingStage.IDLE, null, withoutNotifications = true),
            )
        assertContinues(without, SetupTags.action(SetupStep.PAIRING, SetupAction.PAIR_IN_APP), listOf("start"))
    }

    @Test
    fun `on Android 17, open developer options with them reading off says it cannot tell, and continue opens them`() {
        val open = SetupTags.action(SetupStep.WIRELESS_DEBUGGING, SetupAction.OPEN_DEVELOPER_OPTIONS)
        assertContinues(NO_HELPER.copy(wirelessDebugging = false), open, emptyList())
    }

    @Test
    fun `on Android 17, About phone in the dialog that cannot tell opens it and pairs not`() {
        developerOptions(on = false)
        onAndroid17 {
            tap(notPaired, SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING))
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertExists()
            compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_OPEN).performClick()
            compose.waitForIdle()
            assertEquals(Settings.ACTION_DEVICE_INFO_SETTINGS, shadowOf(app).nextStartedActivity.action)
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertDoesNotExist()
            assertEquals(emptyList<String>(), pairing.asked)
        }
    }
}
