package dev.phoneagent.app.ui.setup

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import dev.phoneagent.app.setup.DeveloperOptionsRead
import dev.phoneagent.app.setup.FactSource
import dev.phoneagent.app.setup.LaunchMark
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.PairingActions
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.PairingNotifier
import dev.phoneagent.app.setup.PrefsNotificationsAsked
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupMonitor
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.SwitchStage
import dev.phoneagent.app.setup.report
import dev.phoneagent.app.setup.setupPrefs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.Executor

private const val NOTIFICATIONS = Manifest.permission.POST_NOTIFICATIONS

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
    private var unpairs = 0

    /** What the page asked of the pairing, in order; [without] follows "without notifications". */
    private class FakePairing(
        private val without: () -> Unit,
    ) : PairingActions {
        val asked = mutableListOf<String>()

        override fun start() {
            asked += "start"
        }

        override fun withoutNotifications() {
            asked += "without notifications"
            without()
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

    /** As the pairing does: the page reads that the user went to pair without the notification. */
    private val pairing: FakePairing =
        FakePairing {
            source.facts = source.facts.copy(pairing = source.facts.pairing.copy(withoutNotifications = true))
            viewModel.refresh()
        }

    private val notifications = app.getSystemService(NotificationManager::class.java)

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

        override fun withdraw() {
            asked += "withdraw"
        }
    }

    private val autoSetup = FakeAutoSetup()

    /** How many notes that the system asked are lost before they are written, as with the process. */
    private var lostNotes = 0

    /** Runs the monitor's reads where they are asked for, so the page has them at once. */
    private val inline = Executor(Runnable::run).asCoroutineDispatcher()

    private val viewModel: SetupViewModel =
        SetupViewModel(
            { scope ->
                SetupMonitor(source, scope, inline, SetupConfig(), { launches++ }, { "diagnostics ${it.facts.sdk}" })
            },
            { pairing },
            { autoSetup },
            { if (lostNotes > 0) lostNotes-- else PrefsNotificationsAsked(app).write() },
            { unpairs++ },
        )

    /** The activity the page shows in, for the permission request. */
    private lateinit var activity: ComponentActivity

    /** The developer options are on, as the facts say: pairing goes to them. */
    @Before
    fun developerOptionsOn() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
    }

    private fun show() {
        compose.setContent {
            activity = LocalActivity.current as ComponentActivity
            SetupDestination(viewModel)
        }
        compose.waitForIdle()
    }

    /**
     * The pairing step to do, with its "pair" button on screen; notifications [on] or off, for the
     * system as for the facts. Off is how Android 13 on has them without the permission. [asked]
     * is the facts' note that the system asked for it before.
     */
    private fun showPairing(
        on: Boolean = true,
        asked: Boolean = false,
    ): String {
        shadowOf(notifications).setNotificationsEnabled(on)
        source.facts =
            NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED, notificationsOn = on, notificationsAsked = asked)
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

    /** The pairing step's button for [action]. */
    private fun onPairing(action: SetupAction): String {
        val tag = SetupTags.action(SetupStep.PAIRING, action)
        scrollTo(tag)
        return tag
    }

    /** The pairing step asks to turn the notification on with [action], and "open wireless debugging" pairs. */
    private fun assertAsksFirst(action: SetupAction) {
        compose.onNodeWithTag(onPairing(action)).assertExists()
        compose.onNodeWithTag(SetupTags.action(SetupStep.PAIRING, SetupAction.START_PAIRING)).assertDoesNotExist()
        val before = pairing.asked.toList()
        compose.onNodeWithTag(onPairing(SetupAction.PAIR_IN_APP)).performClick()
        compose.waitForIdle()
        assertEquals(before + "start", pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `without the notification permission pair explains first, and skipped it opens nothing`() {
        val pair = showPairing(on = false)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertExists()
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
        assertNull(shadowOf(app).nextStartedActivity)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_SKIP).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
        assertNull("nothing opened", shadowOf(app).nextStartedActivity)
        assertNull("the system was not asked", shadowOf(activity).lastRequestedPermission)
        assertFalse("nor noted as asked", noted())
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertDoesNotExist()
        assertAsksFirst(SetupAction.OPEN_NOTIFICATION_SETTINGS)
    }

    /** The setup's preferences note that the system asked for notifications. */
    private fun noted(): Boolean = setupPrefs(app).getBoolean("notifications_asked", false)

    @Test
    fun `the system's question is noted for good as it is asked, not before`() {
        val pair = showPairing(on = false)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        assertFalse("not while explaining", noted())
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        assertTrue("the system asks, its answer still to come", noted())
        assertEquals(
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toList(),
        )
    }

    @Test
    fun `a note of the question lost before it was written is written with the system's answer`() {
        // Noted on the io dispatcher as the system asks: lost here, as with a process that ended
        // before the write. The answer comes to the page, made again then.
        lostNotes = 1
        val pair = showPairing(on = false)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        assertFalse("lost", noted())
        val request = shadowOf(activity).lastRequestedPermission
        @Suppress("DEPRECATION") // How the system answers a permission request; the registry reads it here.
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        compose.waitForIdle()
        assertTrue("noted with the answer", noted())
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
    }

    @Test
    fun `read as denied for good, pair does not explain, asks the system once, and denied asks to turn them on`() {
        // Asked before and no rationale: denied for good, or the question only dismissed, which
        // reads the same. Denied for good, the system answers at once without asking; dismissed,
        // it asks again.
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(NOTIFICATIONS, false)
        val pair = showPairing(on = false, asked = true)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertDoesNotExist()
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals("the system is asked", listOf(NOTIFICATIONS), request?.requestedPermissions?.toList())
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
        @Suppress("DEPRECATION") // How the system answers a permission request; the registry reads it here.
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        compose.waitForIdle()
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
        val opened = generateSequence { shadowOf(app).nextStartedActivity }.map { it.action }.toList()
        assertEquals("the system's question only", listOf("android.content.pm.action.REQUEST_PERMISSIONS"), opened)
        assertAsksFirst(SetupAction.OPEN_NOTIFICATION_SETTINGS)
    }

    @Test
    fun `asked for the notification permission and denied, pair opens nothing and asks to turn them on`() {
        val pair = showPairing(on = false)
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
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
        val opened = generateSequence { shadowOf(app).nextStartedActivity }.map { it.action }.toList()
        // The system's question is the only page opened (PackageManager.ACTION_REQUEST_PERMISSIONS, hidden).
        assertEquals(listOf("android.content.pm.action.REQUEST_PERMISSIONS"), opened)
        assertAsksFirst(SetupAction.OPEN_NOTIFICATION_SETTINGS)
    }

    @Test
    fun `asked for the notification permission and granted, pair goes on to the notification`() {
        val pair = showPairing(on = false)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        val request = shadowOf(activity).lastRequestedPermission
        // As the system has it once granted.
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        @Suppress("DEPRECATION") // How the system answers a permission request; the registry reads it here.
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        compose.waitForIdle()
        assertEquals(listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `granted while the explanation shows, continuing pairs without asking`() {
        val pair = showPairing(on = false)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_ASK).performClick()
        compose.waitForIdle()
        assertNull("the system was not asked", shadowOf(activity).lastRequestedPermission)
        assertEquals(listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `with the permission but notifications turned off, pair asks to turn them on without explaining`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val pair = showPairing(on = false)
        compose.onNodeWithTag(pair).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertDoesNotExist()
        assertNull("the system was not asked", shadowOf(activity).lastRequestedPermission)
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
        assertNull("nothing opened", shadowOf(app).nextStartedActivity)
        assertAsksFirst(SetupAction.OPEN_NOTIFICATION_SETTINGS)
    }

    @Test
    fun `with the pairing channel turned off, pair asks to turn it on, and opens nothing`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        channel(NotificationManager.IMPORTANCE_NONE)
        source.facts = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED, pairingChannelOff = true)
        show()
        compose.onNodeWithTag(onPairing(SetupAction.START_PAIRING)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
        assertNull("nothing opened", shadowOf(app).nextStartedActivity)
        assertAsksFirst(SetupAction.OPEN_CHANNEL_SETTINGS)
    }

    @Test
    fun `with the pairing channel quiet, pair goes on as usual`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        channel(NotificationManager.IMPORTANCE_LOW)
        source.facts = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED, pairingChannelQuiet = true)
        show()
        compose.onNodeWithTag(onPairing(SetupAction.START_PAIRING)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "start"), pairing.asked)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    /** The pairing channel as the user left it: the app makes it high, and cannot lower it. */
    private fun channel(importance: Int) {
        notifications.createNotificationChannel(
            NotificationChannel(PairingNotifier.CHANNEL, "pairing", NotificationManager.IMPORTANCE_HIGH),
        )
        checkNotNull(notifications.getNotificationChannel(PairingNotifier.CHANNEL)).importance = importance
    }

    @Test
    fun `pair again at the page's foot pairs as pair does, explaining the notification first`() {
        shadowOf(notifications).setNotificationsEnabled(false)
        source.facts = SET_UP.copy(notificationsOn = false)
        show()
        val again = SetupTags.page(SetupAction.RE_PAIR)
        scrollTo(again)
        compose.onNodeWithTag(again).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.setup_notifications_text)).assertExists()
        assertEquals("not before the answer", listOf("touch"), pairing.asked)
        compose.onNodeWithTag(SetupTags.NOTIFICATIONS_SKIP).performClick()
        compose.waitForIdle()
        assertEquals(listOf("touch", "without notifications"), pairing.asked)
        assertNull("nothing opened", shadowOf(app).nextStartedActivity)
        scrollTo(again)
        compose.onNodeWithTag(again).performClick()
        compose.waitForIdle()
        val twice = listOf("touch", "without notifications", "without notifications")
        assertEquals("explained once", twice, pairing.asked)
        assertNull(shadowOf(app).nextStartedActivity)
        assertAsksFirst(SetupAction.OPEN_NOTIFICATION_SETTINGS)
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
    fun `unpair, once confirmed, unpairs in the app and opens nothing`() {
        source.facts = SET_UP
        show()
        val unpair = SetupTags.page(SetupAction.UNPAIR)
        scrollTo(unpair)
        compose.onNodeWithTag(unpair).performClick()
        compose.waitForIdle()
        assertEquals("not before the answer", 0, unpairs)
        compose.onNodeWithTag(SetupTags.CONFIRM).performClick()
        compose.waitForIdle()
        assertEquals(1, unpairs)
        assertEquals(emptyList<String>(), autoSetup.asked)
        assertEquals(listOf("touch"), pairing.asked)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `stop automatic setup, once confirmed, goes to the automatic steps and opens nothing`() {
        source.facts = SET_UP
        show()
        val stop = SetupTags.page(SetupAction.STOP_AUTO_SETUP)
        scrollTo(stop)
        compose.onNodeWithTag(stop).performClick()
        compose.waitForIdle()
        assertEquals("not before the answer", emptyList<String>(), autoSetup.asked)
        compose.onNodeWithTag(SetupTags.CONFIRM).performClick()
        compose.waitForIdle()
        assertEquals(listOf("withdraw") to 0, autoSetup.asked to unpairs)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `probe again rereads developer options without a settings callback`() {
        source.facts = NO_HELPER.copy(developerOptions = DeveloperOptionsRead.OFF)
        show()
        val developerOptions = SetupTags.step(SetupStep.DEVELOPER_OPTIONS)
        val issue = compose.onNodeWithText(app.getString(R.string.setup_issue_developer_options_off))
        scrollTo(developerOptions)
        issue.assertExists()

        source.facts = source.facts.copy(developerOptions = DeveloperOptionsRead.ON)
        val reprobe = SetupTags.page(SetupAction.REPROBE)
        scrollTo(reprobe)
        compose.onNodeWithTag(reprobe).performClick()
        compose.waitForIdle()

        assertEquals(listOf("reprobe"), autoSetup.asked)
        scrollTo(developerOptions)
        val card = hasAnyAncestor(hasTestTag(developerOptions))
        compose.onNode(hasText(app.getString(R.string.setup_status_done)) and card).assertExists()
        issue.assertDoesNotExist()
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
