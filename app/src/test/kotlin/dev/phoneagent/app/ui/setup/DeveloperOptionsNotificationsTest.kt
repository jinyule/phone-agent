package dev.phoneagent.app.ui.setup

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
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
import dev.phoneagent.app.setup.FactSource
import dev.phoneagent.app.setup.LaunchMark
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.PairingActions
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.REDACTING_SDK
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupMonitor
import dev.phoneagent.app.setup.SetupStep
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executor

private const val NOTIFICATIONS = Manifest.permission.POST_NOTIFICATIONS

/**
 * "Pair" without the notification permission explains the pairing notification and has the system
 * ask for it before it goes on to pair; with the developer options off, the dialog asking to turn
 * them on comes first, and nothing about notifications. On the way, the developer options are read again: turned
 * off meanwhile, it does not go on, and the dialog asks to turn them on. Only off stops it: read
 * unknown, the user said to go on as they tapped.
 */
@RunWith(AndroidJUnit4::class)
class DeveloperOptionsNotificationsTest {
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

    /** What the page asked of the pairing, in order. */
    private class FakePairing : PairingActions {
        val asked = mutableListOf<String>()

        override fun start() {
            asked += "start"
        }

        override fun withoutNotifications() {
            asked += "without notifications"
        }

        override fun touch() {
            asked += "touch"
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
    private val notifications = app.getSystemService(NotificationManager::class.java)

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

    /** The activity the page shows in, for the permission request. */
    private lateinit var activity: ComponentActivity

    /** The developer options as the system has them now, whatever the facts on the page say. */
    private fun developerOptions(on: Boolean) {
        Settings.Global.putInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, if (on) 1 else 0)
    }

    /** The pairing step to do, without the notification permission; taps "pair". */
    private fun tapPair() {
        shadowOf(notifications).setNotificationsEnabled(false)
        source.facts = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED, notificationsOn = false)
        compose.setContent {
            activity = LocalActivity.current as ComponentActivity
            SetupDestination(viewModel)
        }
        compose.waitForIdle()
        val pair = SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING)
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(pair))
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
    }

    /** As the system has it once the user granted it. */
    private fun granted() {
        shadowOf(app).grantPermissions(NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    /** The system answers its question: granted. */
    private fun answerGranted() {
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(NOTIFICATIONS), request.requestedPermissions.toList())
        granted()
        @Suppress("DEPRECATION") // How the system answers a permission request; the registry reads it here.
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        compose.waitForIdle()
    }

    /** Nothing paired or opened, and the dialog asks to turn the developer options on. */
    private fun assertTurnOnFirst() {
        assertEquals("no search, no notification", listOf("touch"), pairing.asked)
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertExists()
        compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_CONTINUE).assertDoesNotExist()
    }

    @Test
    fun `with the developer options off, pair asks to turn them on before anything about notifications`() {
        developerOptions(on = false)
        tapPair()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertDoesNotExist()
        assertEquals("the system was not asked", null, shadowOf(activity).lastRequestedPermission)
        assertEquals("nothing opened", null, shadowOf(app).nextStartedActivity)
        assertTurnOnFirst()
    }

    @Test
    fun `with the developer options on, pair explains the notification first`() {
        developerOptions(on = true)
        tapPair()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertExists()
        compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertDoesNotExist()
        assertEquals(listOf("touch"), pairing.asked)
    }

    private fun requestNotificationsForPairing() {
        developerOptions(on = true)
        tapPair()
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
    }

    @Test
    fun `turned off before the system's answer, granted does not go on to pair`() {
        requestNotificationsForPairing()
        developerOptions(on = false)
        answerGranted()
        assertTurnOnFirst()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun `on Android 16, granted with the master switch off and wireless debugging still on does not pair`() {
        Settings.Global.putInt(app.contentResolver, WirelessDebuggingSetting.NAME, 1)
        requestNotificationsForPairing()
        developerOptions(on = false)
        answerGranted()
        assertTurnOnFirst()
    }

    @Test
    fun `turned off while explaining, with the permission granted meanwhile, ask does not go on to pair`() {
        developerOptions(on = true)
        tapPair()
        developerOptions(on = false)
        granted()
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        assertEquals("the system was not asked", null, shadowOf(activity).lastRequestedPermission)
        assertTurnOnFirst()
    }

    @Test
    fun `turned off while explaining, skip does not go on to pair`() {
        developerOptions(on = true)
        tapPair()
        developerOptions(on = false)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_SKIP).performClick()
        compose.waitForIdle()
        assertTurnOnFirst()
    }

    @Test
    fun `read unknown, continue then granted goes on to pair without asking again`() {
        developerOptions(on = false)
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", REDACTING_SDK)
        try {
            tapPair()
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertExists()
            compose.onNodeWithTag(SetupTags.DEVELOPER_OPTIONS_CONTINUE).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
            compose.waitForIdle()
            answerGranted()
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_unknown_text)).assertDoesNotExist()
            compose.onNodeWithText(app.getString(R.string.setup_developer_options_first_text)).assertDoesNotExist()
            assertEquals(listOf("touch", "start"), pairing.asked)
            assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }
}
