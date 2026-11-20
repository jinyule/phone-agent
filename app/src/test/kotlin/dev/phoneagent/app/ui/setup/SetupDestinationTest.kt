package dev.phoneagent.app.ui.setup

import android.Manifest
import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.setup.AutoSetupActions
import dev.phoneagent.app.setup.FactSource
import dev.phoneagent.app.setup.LaunchMark
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.PairingActions
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupMonitor
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.SwitchStage
import dev.phoneagent.app.setup.report
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.Executor

/** The setup page over a view model: what its buttons and "copy diagnostics" do. */
@RunWith(AndroidJUnit4::class)
class SetupDestinationTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private class FakeSource(
        var facts: SetupFacts,
    ) : FactSource {
        var reads = 0

        override fun read(): SetupFacts {
            reads++
            return facts
        }

        override fun launches(): LaunchMark = LaunchMark(facts.launch, 0)

        override val changes: Flow<Unit> = MutableSharedFlow()
    }

    private val source = FakeSource(NO_HELPER.copy(launch = report(LaunchKind.NO_CONNECTION)))
    private var launches = 0

    /** What the page asked of the pairing, in order. */
    private class FakePairing : PairingActions {
        val asked = mutableListOf<String>()

        override fun start() {
            asked += "start"
        }

        override fun touch() {
            asked += "touch"
        }

        override fun submit(
            code: PairingDigits,
            port: Int?,
        ) {
            asked += "submit $port"
        }
    }

    private val pairing = FakePairing()

    /** What the page asked of the automatic steps, in order. */
    private class FakeAutoSetup : AutoSetupActions {
        val asked = mutableListOf<String>()

        override fun agree() {
            asked += "agree"
        }

        override fun reopen() {
            asked += "reopen"
        }

        override fun reprobe() {
            asked += "reprobe"
        }
    }

    private val autoSetup = FakeAutoSetup()

    /** Runs the monitor's reads where they are asked for, so the page has them at once. */
    private val inline = Executor(Runnable::run).asCoroutineDispatcher()

    private val viewModel =
        SetupViewModel(
            { scope ->
                SetupMonitor(source, scope, inline, SetupConfig(), { launches++ }, { "diagnostics ${it.facts.sdk}" })
            },
            { pairing },
            { autoSetup },
        )

    /** The activity the page shows in, for the permission request. */
    private lateinit var activity: ComponentActivity

    private fun show() {
        compose.setContent {
            activity = LocalActivity.current as ComponentActivity
            SetupDestination(viewModel)
        }
        compose.waitForIdle()
    }

    /** The pairing step to do, with its "pair" button on screen. */
    private fun showPairing(): String {
        source.facts = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)
        show()
        val pair = SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING)
        scrollTo(pair)
        return pair
    }

    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(tag))
    }

    @Test
    fun `retry asks the monitor for a launch`() {
        show()
        val retry = SetupTags.action(SetupStep.HELPER, SetupAction.RETRY_LAUNCH)
        scrollTo(retry)
        compose.onNodeWithTag(retry).performClick()
        compose.waitForIdle()
        assertEquals(1, launches)
    }

    @Test
    fun `start, on the card or on a step, agrees to the automatic steps and opens nothing`() {
        source.facts = SET_UP.copy(autoSetupAgreed = false, accessibilityListed = false)
        show()
        scrollTo(SetupTags.AGREE)
        compose.onNodeWithTag(SetupTags.AGREE).performClick()
        val onStep = SetupTags.action(SetupStep.PERMISSION, SetupAction.START_AUTO_SETUP)
        scrollTo(onStep)
        compose.onNodeWithTag(onStep).performClick()
        compose.waitForIdle()
        assertEquals(listOf("agree", "agree"), autoSetup.asked)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, launches)
    }

    @Test
    fun `turn on again and probe again go to the automatic steps, and open nothing`() {
        source.facts = SET_UP.copy(permissionGranted = true, accessibilityListed = false)
        show()
        val reopen = SetupTags.action(SetupStep.ACCESSIBILITY, SetupAction.REOPEN_ACCESSIBILITY)
        scrollTo(reopen)
        compose.onNodeWithTag(reopen).performClick()
        source.facts = source.facts.copy(accessibilitySwitch = SwitchStage.NOT_KEPT)
        viewModel.refresh()
        compose.waitForIdle()
        val reprobe = SetupTags.action(SetupStep.ACCESSIBILITY, SetupAction.REPROBE)
        scrollTo(reprobe)
        compose.onNodeWithTag(reprobe).performClick()
        compose.waitForIdle()
        assertEquals(listOf("reopen", "reprobe"), autoSetup.asked)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, launches)
    }

    @Test
    fun `a settings button opens that settings page`() {
        show()
        val open = SetupTags.action(SetupStep.HELPER, SetupAction.OPEN_DEVELOPER_OPTIONS)
        scrollTo(open)
        compose.onNodeWithTag(open).performClick()
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_SETTINGS, started.action)
        assertEquals(0, launches)
    }

    @Test
    fun `a settings button whose page cannot be opened at all says so`() {
        shadowOf(app).checkActivities(true)
        show()
        val open = SetupTags.action(SetupStep.HELPER, SetupAction.OPEN_DEVELOPER_OPTIONS)
        scrollTo(open)
        compose.onNodeWithTag(open).performClick()
        assertEquals(app.getString(R.string.setup_settings_unavailable), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `copy diagnostics puts them on the clipboard, marked sensitive, and says so`() {
        show()
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(SetupTags.COPY).performClick()
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals("diagnostics 36", clip.getItemAt(0).text.toString())
        assertEquals(app.getString(R.string.setup_diagnostics_label), clip.description.label.toString())
        assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        scrollTo(SetupTags.COPY)
        compose.onNodeWithText(app.getString(R.string.setup_diagnostics_copied)).assertExists()
    }

    @Test
    fun `a card's copy diagnostics copies just what the page's own does`() {
        source.facts = NO_HELPER.copy(launch = report(LaunchKind.NO_NONCE))
        show()
        val card = SetupTags.action(SetupStep.HELPER, SetupAction.COPY_DIAGNOSTICS)
        scrollTo(card)
        compose.onNodeWithTag(card).performClick()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val fromCard = clipboard.primaryClip!!
        scrollTo(SetupTags.COPY)
        compose.onNodeWithText(app.getString(R.string.setup_diagnostics_copied)).assertExists()
        clipboard.clearPrimaryClip()
        compose.onNodeWithTag(SetupTags.COPY).performClick()
        val fromPage = clipboard.primaryClip!!
        assertEquals("diagnostics 36", fromCard.getItemAt(0).text.toString())
        assertEquals(fromPage.getItemAt(0).text.toString(), fromCard.getItemAt(0).text.toString())
        assertEquals(fromPage.description.label.toString(), fromCard.description.label.toString())
        assertTrue(fromCard.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertEquals(0, launches)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `pair starts the pairing and opens the developer options, and coming back is told`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val pair = showPairing()
        assertEquals(listOf("touch"), pairing.asked)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "start"), pairing.asked)
        // Robolectric resolves no settings page: the settings home stands for it.
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        assertEquals(0, launches)
    }

    @Test
    fun `without the notification permission pair explains first, and skipped it pairs, once asked`() {
        val pair = showPairing()
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertExists()
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
        assertNull(shadowOf(app).nextStartedActivity)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_SKIP).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        assertNull("the system was not asked", shadowOf(activity).lastRequestedPermission)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertDoesNotExist()
        assertEquals(listOf("touch", "start", "start"), pairing.asked)
    }

    @Test
    fun `asked for the notification permission, pair waits for the system's answer`() {
        val pair = showPairing()
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
        @Suppress("DEPRECATION") // How the system answers a permission request; the registry reads it here.
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        compose.waitForIdle()
        assertEquals("denied, it still pairs", listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `granted while the explanation shows, continuing pairs without asking`() {
        val pair = showPairing()
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        assertNull("the system was not asked", shadowOf(activity).lastRequestedPermission)
        assertEquals(listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `pair again at the page's foot pairs as pair does, explaining the notification first`() {
        source.facts = SET_UP
        show()
        val again = SetupTags.page(SetupAction.RE_PAIR)
        scrollTo(again)
        compose.onNodeWithTag(again).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertExists()
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_SKIP).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        compose.onNodeWithTag(again).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "start", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
        assertEquals(emptyList<String>(), autoSetup.asked)
        assertEquals(0, launches)
    }

    @Test
    fun `probe again at the page's foot goes to the automatic steps, and opens nothing`() {
        source.facts = SET_UP
        show()
        val reprobe = SetupTags.page(SetupAction.REPROBE)
        scrollTo(reprobe)
        compose.onNodeWithTag(reprobe).performClick()
        compose.waitForIdle()
        assertEquals(listOf("reprobe"), autoSetup.asked)
        assertEquals(listOf("touch"), pairing.asked)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, launches)
    }

    @Test
    fun `a code typed on the page goes to the pairing, with its port`() {
        showPairing()
        scrollTo(SetupTags.PAIRING_SUBMIT)
        compose.onNodeWithTag(SetupTags.PAIRING_CODE).performTextInput("482913")
        compose.onNodeWithTag(SetupTags.PAIRING_PORT).performTextInput("37000")
        compose.onNodeWithTag(SetupTags.PAIRING_SUBMIT).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "submit 37000"), pairing.asked)
    }

    @Test
    fun `a refresh reads the facts again`() {
        show()
        val before = source.reads
        viewModel.refresh()
        compose.waitForIdle()
        assertEquals(before + 1, source.reads)
    }
}
