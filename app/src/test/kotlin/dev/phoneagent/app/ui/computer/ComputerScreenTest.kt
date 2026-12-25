package dev.phoneagent.app.ui.computer

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.view.WindowManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.server.Confirm
import dev.phoneagent.app.server.Pairing
import dev.phoneagent.app.server.ServerCounts
import dev.phoneagent.app.server.ServerState
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowDialog

private const val PORT = 29_471
private const val PAGE_TOKEN = "test-page-token-shown-once"

/** The computer page for each kind of state, and the actions its controls ask for. */
@RunWith(AndroidJUnit4::class)
class ComputerScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val asked = mutableListOf<String>()
    private val page = mutableStateOf(ComputerPage())
    private var showing = false

    private val actions =
        object : ComputerActions {
            override fun turn(on: Boolean) {
                asked += "turn $on"
            }

            override fun choosePort(text: String) {
                asked += "port $text"
            }

            override fun chooseConfirm(confirm: Confirm) {
                asked += "confirm $confirm"
            }

            override fun chooseScreenshots(on: Boolean) {
                asked += "screenshots $on"
            }

            override fun allow() {
                asked += "allow"
            }

            override fun newToken() {
                asked += "new token"
            }

            override fun tokenSeen() {
                asked += "token seen"
            }

            override fun unpair() {
                asked += "unpair"
            }

            override fun reset() {
                asked += "reset"
            }
        }

    private fun show(shown: ComputerPage) {
        page.value = shown
        if (!showing) compose.setContent { ComputerScreen(page.value, actions) }
        showing = true
        compose.waitForIdle()
    }

    private fun loaded(
        settings: ToolServerSettings? = ToolServerSettings(port = PORT),
        pairing: Pairing = Pairing.None,
        server: ServerState = ServerState.Off,
    ) = ComputerPage(ToolServerState.Loaded(settings, pairing), server)

    private val paired = Pairing.Paired("0".repeat(64), 1)

    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    /** Clicks [node] on the page, scrolled to first. */
    private fun click(node: SemanticsNodeInteraction) {
        node.performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** Clicks [node] in a dialog, which does not scroll with the page. */
    private fun clickInDialog(node: SemanticsNodeInteraction) {
        node.performClick()
        compose.waitForIdle()
    }

    @Test
    fun beforeTheFilesAreReadItSaysWhatTurningItOnAllowsAndThatItReads() {
        show(ComputerPage())
        text(R.string.computer_risk).assertExists()
        text(R.string.computer_loading).assertExists()
        compose.onNodeWithTag(ComputerTags.SWITCH).assertDoesNotExist()
        text(R.string.computer_new_token).assertDoesNotExist()
    }

    @Test
    fun settingsThatCannotBeReadOfferOnlyTheReset() {
        show(loaded(settings = null, server = ServerState.SettingsBroken))
        text(R.string.computer_risk).assertExists()
        compose.onNodeWithTag(ComputerTags.SWITCH).assertDoesNotExist()
        compose.onNodeWithTag(ComputerTags.PORT).assertDoesNotExist()
        click(text(R.string.computer_reset))
        assertEquals(listOf("reset"), asked)
    }

    @Test
    fun theSwitchShowsTheSettingAndTurnsIt() {
        show(loaded())
        compose.onNodeWithTag(ComputerTags.SWITCH).assertIsOff()
        click(compose.onNodeWithTag(ComputerTags.SWITCH))
        show(loaded(settings = ToolServerSettings(enabled = true, port = PORT)))
        compose.onNodeWithTag(ComputerTags.SWITCH).assertIsOn()
        click(compose.onNodeWithTag(ComputerTags.SWITCH))
        assertEquals(listOf("turn true", "turn false"), asked)
    }

    @Test
    fun itSaysWhatTheServerDoes() {
        val on = ToolServerSettings(enabled = true, port = PORT)
        val cases =
            listOf(
                loaded(server = ServerState.Off) to context.getString(R.string.computer_off),
                loaded(server = ServerState.Starting) to context.getString(R.string.computer_off),
                loaded(on, server = ServerState.Starting) to context.getString(R.string.toolserver_starting),
                loaded(on, server = ServerState.Unpaired) to context.getString(R.string.toolserver_unpaired),
                loaded(on, server = ServerState.PortTaken(PORT)) to
                    context.getString(R.string.toolserver_port_taken, PORT),
                loaded(on, paired, ServerState.Listening(PORT, paused = false)) to
                    context.getString(R.string.toolserver_listening, PORT),
                loaded(on, paired, ServerState.Listening(PORT, paused = true)) to
                    context.getString(R.string.toolserver_paused, PORT),
            )
        val shown =
            cases.map { (shown, _) ->
                show(shown)
                compose
                    .onNodeWithTag(ComputerTags.STATUS)
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.Text]
                    .joinToString { it.text }
            }
        assertEquals(cases.map { it.second }, shown)
    }

    @Test
    fun pausedItOffersAllowAgain() {
        show(loaded(server = ServerState.Listening(PORT, paused = false)))
        text(R.string.toolserver_allow).assertDoesNotExist()
        show(loaded(server = ServerState.Listening(PORT, paused = true)))
        click(text(R.string.toolserver_allow))
        assertEquals(listOf("allow"), asked)
    }

    @Test
    fun pausedWhileTheServerDoesNotListenItSaysSoAndOffersAllowAgain() {
        val on = ToolServerSettings(enabled = true, port = PORT)
        val notListening =
            listOf(
                loaded(server = ServerState.Off),
                loaded(on, paired, ServerState.Starting),
                loaded(on, server = ServerState.Unpaired),
                loaded(on, paired, ServerState.PortTaken(PORT)),
                loaded(settings = null, paired, ServerState.SettingsBroken),
            )
        for (page in notListening) {
            asked.clear()
            show(page.copy(paused = true))
            compose.onNodeWithTag(ComputerTags.STILL_PAUSED).assertExists("still paused: ${page.server}")
            click(text(R.string.toolserver_allow))
            assertEquals("allowed from ${page.server}", listOf("allow"), asked)
            show(page)
            compose.onNodeWithTag(ComputerTags.STILL_PAUSED).assertDoesNotExist()
            text(R.string.toolserver_allow).assertDoesNotExist()
        }
    }

    @Test
    fun pausedWhileTheServerListensItsStatusAloneSaysSo() {
        show(loaded(server = ServerState.Listening(PORT, paused = true)).copy(paused = true))
        compose.onNodeWithTag(ComputerTags.STILL_PAUSED).assertDoesNotExist()
        text(R.string.toolserver_allow).assertExists()
    }

    @Test
    fun aPauseThatCouldNotBeSavedIsTold() {
        show(loaded())
        compose.onNodeWithTag(ComputerTags.PAUSE_UNSAVED).assertDoesNotExist()
        show(loaded().copy(pauseUnsaved = true))
        compose
            .onNodeWithTag(ComputerTags.PAUSE_UNSAVED)
            .performScrollTo()
            .assertTextEquals(context.getString(R.string.computer_pause_unsaved))
        show(loaded(settings = null, server = ServerState.SettingsBroken).copy(pauseUnsaved = true))
        compose.onNodeWithTag(ComputerTags.PAUSE_UNSAVED).assertExists()
    }

    @Test
    fun aPortIsAskedForOnceTyped() {
        show(loaded())
        compose.onNodeWithTag(ComputerTags.PORT).assertTextContains(PORT.toString())
        text(R.string.computer_port_use).assertIsNotEnabled()
        compose.onNodeWithTag(ComputerTags.PORT).performScrollTo().performTextReplacement("29500")
        text(R.string.computer_port_use).assertIsEnabled()
        click(text(R.string.computer_port_use))
        assertEquals(listOf("port 29500"), asked)
    }

    @Test
    fun theConfirmationsAndTheScreenshotsAreChosenHere() {
        show(loaded())
        click(text(R.string.computer_confirm_refuse))
        show(loaded(ToolServerSettings(port = PORT, confirm = Confirm.REFUSE)))
        click(text(R.string.computer_confirm_wait))
        compose.onNodeWithTag(ComputerTags.SCREENSHOTS).assertIsOn()
        click(compose.onNodeWithTag(ComputerTags.SCREENSHOTS))
        assertEquals(listOf("confirm REFUSE", "confirm ON_PHONE", "screenshots false"), asked)
    }

    @Test
    fun unpairedANewTokenIsMadeAtOnce() {
        show(loaded())
        text(R.string.computer_unpaired_how).assertExists()
        text(R.string.computer_unpair).assertDoesNotExist()
        click(text(R.string.computer_new_token))
        assertEquals(listOf("new token"), asked)
    }

    @Test
    fun pairedANewTokenIsMadeOnlyOnceTheReplacementIsConfirmed() {
        show(loaded(pairing = paired))
        text(R.string.computer_paired).assertExists()
        click(text(R.string.computer_new_token))
        text(R.string.computer_new_token_replaces).assertExists()
        clickInDialog(text(R.string.computer_cancel))
        text(R.string.computer_new_token_replaces).assertDoesNotExist()
        assertEquals(emptyList<String>(), asked)
        click(text(R.string.computer_new_token))
        clickInDialog(compose.onNodeWithTag(ComputerTags.REPLACE))
        assertEquals(listOf("new token"), asked)
        click(text(R.string.computer_unpair))
        assertEquals(listOf("new token", "unpair"), asked)
    }

    @Test
    fun aNewTokenIsShownInADialogKeptOutOfScreenshotsUntilSeen() {
        show(loaded(pairing = paired).copy(token = PAGE_TOKEN))
        compose.onNodeWithTag(ComputerTags.TOKEN).assertTextEquals(PAGE_TOKEN)
        text(R.string.computer_token_once).assertExists()
        val window = requireNotNull(ShadowDialog.getLatestDialog()?.window) { "the token's dialog" }
        assertNotEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        clickInDialog(text(R.string.computer_token_done))
        assertEquals(listOf("token seen"), asked)
    }

    @Test
    fun theTokenIsCopiedMarkedSensitive() {
        show(loaded(pairing = paired).copy(token = PAGE_TOKEN))
        clickInDialog(text(R.string.computer_token_copy))
        val clip = requireNotNull(context.getSystemService(ClipboardManager::class.java).primaryClip) { "copied" }
        assertEquals(PAGE_TOKEN, clip.getItemAt(0).text.toString())
        assertEquals(true, clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertEquals("still shown", listOf<String>(), asked)
    }

    @Test
    fun theConnectionsNotServedAreCountedOnceThereAreAny() {
        show(loaded())
        compose.onNodeWithTag(ComputerTags.COUNTS).assertDoesNotExist()
        show(loaded().copy(counts = ServerCounts(turnedAway = 3, dropped = 2, acceptFailed = 1)))
        compose
            .onNodeWithTag(ComputerTags.COUNTS)
            .assertTextEquals(context.getString(R.string.computer_counts, 3L, 2L, 1L))
    }

    @Test
    fun aChangeThatDidNotTakeSaysWhy() {
        show(loaded().copy(problem = ComputerProblem.PORT))
        text(R.string.computer_port_invalid).assertExists()
        show(loaded().copy(problem = ComputerProblem.STORAGE))
        text(R.string.computer_storage).assertExists()
        text(R.string.computer_port_invalid).assertDoesNotExist()
    }
}
