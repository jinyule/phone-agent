package dev.phoneagent.app.ui.setup

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import dev.phoneagent.app.setup.AndroidFacts
import dev.phoneagent.app.setup.DeveloperOptionsRead
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.PairingProblem
import dev.phoneagent.app.setup.PairingStage
import dev.phoneagent.app.setup.PairingState
import dev.phoneagent.app.setup.REDACTING_SDK
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.STEPS
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupState
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.idlePairing
import dev.phoneagent.app.setup.noAutoSetup
import dev.phoneagent.app.setup.noKeyLeft
import dev.phoneagent.app.setup.noSurfaces
import dev.phoneagent.app.setup.notUnpairing
import dev.phoneagent.app.setup.report
import dev.phoneagent.core.ports.SurfaceCapability
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** The setup page and the chat's banner, for each kind of state. */
@RunWith(AndroidJUnit4::class)
class SetupScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = mutableListOf<SetupAction>()
    private var copies = 0
    private val state = mutableStateOf<SetupState?>(null)
    private val copied = mutableStateOf(false)
    private var showing = false

    /** What the pairing panel sent, as `digits port`. */
    private val paired = mutableListOf<String>()

    private fun stateOf(
        facts: SetupFacts,
        retrying: Boolean = false,
    ) = SetupState(facts, STEPS.evaluate(facts), retrying)

    /** Shows the page for [shown]; a test sets the content once, later calls change what it shows. */
    private fun show(
        shown: SetupState?,
        done: Boolean = false,
    ) {
        state.value = shown
        copied.value = done
        if (!showing) {
            compose.setContent {
                SetupScreen(state.value, copied.value, { actions += it }, { copies++ }) { code, port ->
                    paired += "${code.digits} $port"
                }
            }
        }
        showing = true
        compose.waitForIdle()
    }

    private var opened = 0

    private fun showBanner(shown: SetupState?) {
        state.value = shown
        compose.setContent { SetupBanner(state.value) { opened++ } }
    }

    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    /** Scrolls the page to [tag], which the lazy list may not have composed yet. */
    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(tag))
    }

    @Test
    fun `before the first read it says it is reading`() {
        show(null)
        text(R.string.setup_loading).assertExists()
        text(R.string.setup_intro).assertDoesNotExist()
    }

    @Test
    fun `each step this phone needs has its card with its status, and the others none`() {
        show(stateOf(NO_HELPER.copy(developerOptions = DeveloperOptionsRead.OFF, accessibilityListed = false)))
        val card = hasAnyAncestor(hasTestTag(SetupTags.step(SetupStep.DEVELOPER_OPTIONS)))
        compose.onNode(hasText(context.getString(R.string.setup_status_todo)) and card).assertExists()
        compose.onNode(hasText(context.getString(R.string.setup_issue_developer_options_off)) and card).assertExists()
        for (step in SetupStep.entries - SetupStep.BACKGROUND_SCREEN) {
            scrollTo(SetupTags.step(step))
            compose.onNodeWithTag(SetupTags.step(step)).assertExists()
        }
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(SetupTags.step(SetupStep.BACKGROUND_SCREEN)).assertDoesNotExist()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun `on Android 17 a zero reading leaves developer options unknown and wireless debugging next`() {
        val state = showDeveloperOptions(REDACTING_SDK, enabled = false)
        developerOptionsText(R.string.setup_status_unknown).assertExists()
        developerOptionsText(R.string.setup_issue_developer_options_unreadable).assertExists()
        developerOptionsText(R.string.setup_issue_developer_options_off).assertDoesNotExist()
        compose.onNode(hasClickAction() and inDeveloperOptionsCard).assertDoesNotExist()
        assertEquals(SetupStep.WIRELESS_DEBUGGING, state.view.current?.step)
        val wireless = SetupTags.step(SetupStep.WIRELESS_DEBUGGING)
        scrollTo(wireless)
        val open = SetupTags.action(SetupStep.WIRELESS_DEBUGGING, SetupAction.OPEN_DEVELOPER_OPTIONS)
        compose.onNodeWithTag(open).assertIsEnabled()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun `on Android 16 a zero reading means developer options are off`() {
        val state = showDeveloperOptions(Build.VERSION_CODES.BAKLAVA, enabled = false)
        developerOptionsText(R.string.setup_status_todo).assertExists()
        developerOptionsText(R.string.setup_issue_developer_options_off).assertExists()
        developerOptionsText(R.string.setup_issue_developer_options_unreadable).assertDoesNotExist()
        assertEquals(SetupStep.DEVELOPER_OPTIONS, state.view.current?.step)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun `on Android 17 a one reading marks developer options done`() {
        val state = showDeveloperOptions(REDACTING_SDK, enabled = true)
        developerOptionsText(R.string.setup_status_done).assertExists()
        developerOptionsText(R.string.setup_issue_developer_options_off).assertDoesNotExist()
        developerOptionsText(R.string.setup_issue_developer_options_unreadable).assertDoesNotExist()
        assertEquals(SetupStep.WIRELESS_DEBUGGING, state.view.current?.step)
    }

    private val developerOptionsTag = SetupTags.step(SetupStep.DEVELOPER_OPTIONS)
    private val inDeveloperOptionsCard = hasAnyAncestor(hasTestTag(developerOptionsTag))

    private fun developerOptionsText(id: Int) =
        compose.onNode(hasText(context.getString(id)) and inDeveloperOptionsCard)

    private fun showDeveloperOptions(
        sdk: Int,
        enabled: Boolean,
    ): SetupState {
        val resolver = context.contentResolver
        Settings.Global.putInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, if (enabled) 1 else 0)
        Settings.Global.putInt(resolver, WirelessDebuggingSetting.NAME, 0)
        val source =
            AndroidFacts(
                context,
                lazyOf(FakeHelperPort()),
                MutableStateFlow(null),
                MutableStateFlow(0L),
                MutableStateFlow(null),
                idlePairing(),
                noAutoSetup(),
                noSurfaces(),
                SetupConfig(),
                notUnpairing(),
                noKeyLeft(),
            )
        val actualSdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        val facts =
            try {
                source.read()
            } finally {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", actualSdk)
            }
        val state = stateOf(facts.copy(wifi = true, wifiPending = false))
        show(state)
        scrollTo(developerOptionsTag)
        return state
    }

    @Test
    fun `below Android 14 only accessibility shows, and the page says why tasks run on the main screen`() {
        show(stateOf(SET_UP.copy(sdk = 30, accessibilityListed = false)))
        compose.onNodeWithTag(SetupTags.step(SetupStep.ACCESSIBILITY)).assertExists()
        compose.onNodeWithTag(SetupTags.step(SetupStep.HELPER)).assertDoesNotExist()
        scrollTo(SetupTags.COPY)
        text(R.string.setup_mode_main_screen).assertExists()
        text(R.string.setup_mode_reason_api_too_old).assertExists()
    }

    @Test
    fun `the opening says what the buttons do, and from Android 14 what the app changes once agreed`() {
        show(stateOf(SET_UP))
        text(R.string.setup_intro).assertExists()
        text(R.string.setup_intro_automatic).assertExists()
        show(stateOf(SET_UP.copy(sdk = 33, accessibilityListed = false)))
        text(R.string.setup_intro).assertExists()
        text(R.string.setup_intro_automatic).assertDoesNotExist()
    }

    @Test
    fun `the choice to have tasks run in front of the user is last on the page`() {
        show(stateOf(SET_UP))
        scrollTo(SetupTags.RUN_IN_FRONT)

        val copy = compose.onNodeWithTag(SetupTags.COPY).getUnclippedBoundsInRoot()
        val choice = compose.onNodeWithTag(SetupTags.RUN_IN_FRONT).getUnclippedBoundsInRoot()
        assertTrue("$choice below $copy", choice.top >= copy.bottom)
    }

    @Test
    fun `where tasks run shows only once it is settled`() {
        show(stateOf(SET_UP.copy(capability = SurfaceCapability.Available(false))))
        scrollTo(SetupTags.COPY)
        text(R.string.setup_mode_background_screen).assertExists()
        show(stateOf(SET_UP))
        scrollTo(SetupTags.COPY)
        text(R.string.setup_mode_main_screen).assertDoesNotExist()
        text(R.string.setup_mode_background_screen).assertDoesNotExist()
    }

    @Test
    fun `what the automatic steps do shows above the steps while the page asks, and start agrees to them`() {
        show(stateOf(SET_UP))
        compose.onNodeWithTag(SetupTags.AGREEMENT).assertDoesNotExist()
        show(stateOf(SET_UP.copy(autoSetupAgreed = false, accessibilityListed = false)))
        text(R.string.setup_agreement_text).assertExists()
        val card = compose.onNodeWithTag(SetupTags.AGREEMENT).getBoundsInRoot()
        val first = compose.onNodeWithTag(SetupTags.step(SetupStep.WIFI)).getBoundsInRoot()
        assertTrue("$card above $first", card.bottom <= first.top)
        compose.onNodeWithTag(SetupTags.AGREE).performClick()
        assertEquals(listOf(SetupAction.START_AUTO_SETUP), actions)
    }

    @Test
    fun `a step's buttons do what they say`() {
        show(stateOf(NO_HELPER.copy(launch = report(LaunchKind.NO_CONNECTION))))
        val helper = SetupStep.HELPER
        scrollTo(SetupTags.action(helper, SetupAction.RETRY_LAUNCH))
        text(R.string.setup_issue_no_connection).assertExists()
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.OPEN_DEVELOPER_OPTIONS)).performClick()
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.RETRY_LAUNCH)).performClick()
        assertEquals(listOf(SetupAction.OPEN_DEVELOPER_OPTIONS, SetupAction.RETRY_LAUNCH), actions)
    }

    @Test
    fun `while a retry runs its button waits, and the others still work`() {
        show(stateOf(NO_HELPER.copy(launch = report(LaunchKind.NO_CONNECTION)), retrying = true))
        val helper = SetupStep.HELPER
        scrollTo(SetupTags.action(helper, SetupAction.RETRY_LAUNCH))
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.RETRY_LAUNCH)).assertIsNotEnabled()
        text(R.string.setup_retrying).assertExists()
        text(R.string.setup_action_retry).assertDoesNotExist()
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.OPEN_DEVELOPER_OPTIONS)).assertIsEnabled()
    }

    private val notPaired = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)

    /** Shows [facts] with the pairing panel's button on screen. */
    private fun showPanel(facts: SetupFacts = notPaired) {
        show(stateOf(facts))
        scrollTo(SetupTags.PAIRING_SUBMIT)
    }

    private fun type(
        tag: String,
        typed: String,
    ) = compose.onNodeWithTag(tag).performTextInput(typed)

    private fun submit() {
        compose.onNodeWithTag(SetupTags.PAIRING_SUBMIT).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `the pairing step has the panel, with where to find the code and what becomes of it`() {
        showPanel()
        val card = hasAnyAncestor(hasTestTag(SetupTags.step(SetupStep.PAIRING)))
        for (id in listOf(R.string.setup_pairing_hint, R.string.setup_pairing_in_app, R.string.setup_pairing_privacy)) {
            compose.onNode(hasText(context.getString(id)) and card).assertExists()
        }
        compose.onNode(hasTestTag(SetupTags.PAIRING_CODE) and card).assertExists()
        compose.onNode(hasTestTag(SetupTags.PAIRING_PORT) and card).assertExists()
        show(stateOf(NO_HELPER))
        compose.onNodeWithTag(SetupTags.PAIRING_CODE).assertDoesNotExist()
    }

    @Test
    fun `a code typed is sent with the port, normalized, and its box empties`() {
        showPanel()
        type(SetupTags.PAIRING_CODE, " 482-913 ")
        type(SetupTags.PAIRING_PORT, " 37000 ")
        submit()
        assertEquals(listOf("482913 37000"), paired)
        compose.onNodeWithTag(SetupTags.PAIRING_CODE).assert(editable(""))
        compose.onNodeWithTag(SetupTags.PAIRING_PORT).assert(editable(" 37000 "))
        type(SetupTags.PAIRING_CODE, "130572")
        compose.onNodeWithTag(SetupTags.PAIRING_PORT).performTextClearance()
        submit()
        assertEquals("no port: the one found", listOf("482913 37000", "130572 null"), paired)
    }

    @Test
    fun `what is no code, or no port, is said and not sent, until typed again`() {
        showPanel()
        type(SetupTags.PAIRING_CODE, "48291")
        submit()
        compose
            .onNodeWithTag(
                SetupTags.PAIRING_WRONG,
            ).assert(hasText(context.getString(R.string.setup_issue_pairing_code_invalid)))
        type(SetupTags.PAIRING_CODE, "3")
        compose.onNodeWithTag(SetupTags.PAIRING_WRONG).assertDoesNotExist()
        type(SetupTags.PAIRING_PORT, "70000")
        submit()
        compose
            .onNodeWithTag(
                SetupTags.PAIRING_WRONG,
            ).assert(hasText(context.getString(R.string.setup_pairing_port_invalid)))
        assertEquals(emptyList<String>(), paired)
        compose.onNodeWithTag(SetupTags.PAIRING_CODE).assert(editable("482913"))
    }

    @Test
    fun `while paired, pairing again has the panel on step 3, and once it ends none`() {
        showPanel(SET_UP.copy(pairing = PairingState(PairingStage.SEARCHING, null)))
        val card = hasAnyAncestor(hasTestTag(SetupTags.step(SetupStep.PAIRING)))
        compose.onNode(hasTestTag(SetupTags.PAIRING_CODE) and card).assertExists()
        compose.onNode(hasTestTag(SetupTags.PAIRING_SUBMIT) and card).assertIsEnabled()
        show(stateOf(SET_UP.copy(pairing = PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE))))
        compose.onNodeWithTag(SetupTags.PAIRING_CODE).assertDoesNotExist()
    }

    @Test
    fun `while a code pairs the button waits`() {
        showPanel(notPaired.copy(pairing = PairingState(PairingStage.PAIRING, null)))
        compose.onNodeWithTag(SetupTags.PAIRING_SUBMIT).assertIsNotEnabled()
        text(R.string.pairing_in_progress).assertExists()
        show(stateOf(notPaired))
        compose.onNodeWithTag(SetupTags.PAIRING_SUBMIT).assertIsEnabled()
    }

    @Test
    fun `what keeps the notification from showing is said on the panel, with its settings`() {
        val went = notPaired.copy(pairing = PairingState(PairingStage.SEARCHING, null))
        showPanel(went.copy(notificationsOn = false))
        val off = SetupTags.action(SetupStep.PAIRING, SetupAction.OPEN_NOTIFICATION_SETTINGS)
        scrollTo(off)
        text(R.string.setup_issue_pairing_notifications_off).assertExists()
        compose.onNodeWithTag(off).performClick()
        show(stateOf(went.copy(pairingChannelQuiet = true)))
        val quiet = SetupTags.action(SetupStep.PAIRING, SetupAction.OPEN_CHANNEL_SETTINGS)
        scrollTo(quiet)
        text(R.string.setup_issue_pairing_channel_quiet).assertExists()
        compose.onNodeWithTag(quiet).performClick()
        assertEquals(listOf(SetupAction.OPEN_NOTIFICATION_SETTINGS, SetupAction.OPEN_CHANNEL_SETTINGS), actions)
    }

    @Test
    fun `where the step asks to turn the notification on, the panel is the way left without it`() {
        val went = PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE, withoutNotifications = true)
        showPanel(notPaired.copy(pairing = went, notificationsOn = false))
        val card = hasAnyAncestor(hasTestTag(SetupTags.step(SetupStep.PAIRING)))
        compose
            .onNode(
                hasText(context.getString(R.string.setup_issue_pairing_notifications_off)) and card,
            ).assertExists()
        compose.onNode(hasText(context.getString(R.string.setup_pairing_hint)) and card).assertDoesNotExist()
        for (id in listOf(R.string.setup_pairing_in_app, R.string.setup_issue_pairing_wrong_code)) {
            compose.onNode(hasText(context.getString(id)) and card).assertExists()
        }
        compose.onNode(hasTestTag(SetupTags.PAIRING_CODE) and card).assertExists()
        val turnOn = SetupTags.action(SetupStep.PAIRING, SetupAction.OPEN_NOTIFICATION_SETTINGS)
        scrollTo(turnOn)
        compose.onNodeWithTag(turnOn).performClick()
        val inApp = SetupTags.action(SetupStep.PAIRING, SetupAction.PAIR_IN_APP)
        scrollTo(inApp)
        val label = context.getString(R.string.setup_action_pair_in_app)
        compose.onNodeWithTag(inApp).assert(hasText(label)).performClick()
        assertEquals(listOf(SetupAction.OPEN_NOTIFICATION_SETTINGS, SetupAction.PAIR_IN_APP), actions)
        show(stateOf(notPaired))
        compose.onNodeWithTag(inApp).assertDoesNotExist()
    }

    @Test
    fun `copy diagnostics asks for a copy, and says when it is done`() {
        show(stateOf(SET_UP))
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(SetupTags.COPY).performClick()
        assertEquals(1, copies)
        text(R.string.setup_diagnostics_copied).assertDoesNotExist()
        show(stateOf(SET_UP), done = true)
        scrollTo(SetupTags.COPY)
        text(R.string.setup_diagnostics_copied).assertExists()
    }

    @Test
    fun `the page's own actions show as the view has them, in the row of copy diagnostics, and do what they say`() {
        val view = STEPS.evaluate(SET_UP)
        val row = hasAnyAncestor(hasTestTag(SetupTags.PAGE_ACTIONS))
        val again = SetupTags.page(SetupAction.RE_PAIR)
        val reprobe = SetupTags.page(SetupAction.REPROBE)
        show(SetupState(SET_UP, view.copy(pageActions = listOf(SetupAction.RE_PAIR)), false))
        scrollTo(SetupTags.COPY)
        compose.onNode(hasTestTag(SetupTags.COPY) and row).assertExists()
        compose
            .onNode(hasTestTag(again) and row)
            .assert(hasText(context.getString(R.string.setup_action_re_pair)))
            .performClick()
        compose.onNodeWithTag(reprobe).assertDoesNotExist()
        show(SetupState(SET_UP, view.copy(pageActions = listOf(SetupAction.REPROBE, SetupAction.RE_PAIR)), false))
        scrollTo(SetupTags.COPY)
        compose
            .onNode(hasTestTag(reprobe) and row)
            .assert(hasText(context.getString(R.string.setup_action_reprobe)))
            .performClick()
        compose.onNode(hasTestTag(again) and row).assertExists()
        show(SetupState(SET_UP, view.copy(pageActions = emptyList()), false))
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(again).assertDoesNotExist()
        compose.onNodeWithTag(reprobe).assertDoesNotExist()
        assertEquals(listOf(SetupAction.RE_PAIR, SetupAction.REPROBE), actions)
        assertEquals(0, copies)
    }

    /**
     * Whether [layout] lost some of its text: lines past its most, an ellipsis, or a line wider than
     * the text was given. Not [TextLayoutResult.hasVisualOverflow], which a line narrower than the
     * width offered sets too.
     */
    private fun cut(layout: TextLayoutResult): Boolean =
        layout.didOverflowHeight ||
            layout.multiParagraph.didExceedMaxLines ||
            (0 until layout.lineCount).any { line ->
                layout.isLineEllipsized(line) || layout.getLineRight(line) > layout.size.width
            }

    /**
     * On a page 160 dp wide, about a small phone at twice the font size: each button of the foot row
     * is whole within the page, and no label is cut, so the row wraps. Native graphics, so text has
     * its real width.
     */
    private fun assertFootWrapsWhole() {
        show(stateOf(SET_UP))
        scrollTo(SetupTags.COPY)
        val page = compose.onNodeWithTag(SetupTags.LIST).getBoundsInRoot()
        val buttons =
            listOf(
                SetupTags.page(SetupAction.REPROBE) to actionText(SetupAction.REPROBE),
                SetupTags.page(SetupAction.RE_PAIR) to actionText(SetupAction.RE_PAIR),
                SetupTags.page(SetupAction.UNPAIR) to actionText(SetupAction.UNPAIR),
                SetupTags.page(SetupAction.STOP_AUTO_SETUP) to actionText(SetupAction.STOP_AUTO_SETUP),
                SetupTags.COPY to R.string.setup_copy_diagnostics,
            )
        val wrong =
            buttons.mapNotNull { (tag, label) ->
                val bounds = compose.onNodeWithTag(tag).getBoundsInRoot()
                val text =
                    compose.onNode(
                        hasText(context.getString(label)) and hasAnyAncestor(hasTestTag(tag)),
                        useUnmergedTree = true,
                    )
                val layouts = mutableListOf<TextLayoutResult>()
                text
                    .fetchSemanticsNode()
                    .config[SemanticsActions.GetTextLayoutResult]
                    .action
                    ?.invoke(layouts)
                when {
                    bounds.left < page.left || bounds.right > page.right -> "$tag out of the page: $bounds, $page"
                    cut(layouts.single()) -> "$tag cut"
                    else -> null
                }
            }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    @Config(qualifiers = "w160dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `on a narrow page the foot row wraps, and no button or label is cut`() {
        assertFootWrapsWhole()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w160dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `in Chinese on a narrow page the foot row wraps, and no button or label is cut`() {
        assertFootWrapsWhole()
    }

    @Test
    fun `the banner names the step that holds the setup up and opens the setup`() {
        showBanner(stateOf(NO_HELPER.copy(wifi = false)))
        val step = context.getString(R.string.setup_step_wifi)
        compose.onNodeWithText(context.getString(R.string.setup_banner, step)).performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `no banner once the setup is done, or before the first read`() {
        showBanner(stateOf(NO_HELPER))
        compose.onNodeWithTag(SetupTags.BANNER).assertExists()
        state.value = stateOf(SET_UP)
        compose.onNodeWithTag(SetupTags.BANNER).assertDoesNotExist()
        state.value = null
        compose.onNodeWithTag(SetupTags.BANNER).assertDoesNotExist()
    }

    private fun editable(text: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text))
}
