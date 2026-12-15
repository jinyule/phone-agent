package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The main display's banner on one line, with "Details" beside it, opens to its whole text and why
 * the task runs on the main display. The dialog is a window of its own, laid out at the phone's
 * font scale and in the height of the window, so these set both rather than the chat's density.
 * However short the window (the keyboard open), all of that text can be read, scrolled into view
 * where it does not fit, and the button that closes it is whole; the dialog stays until it is
 * closed, also once the banner shows whole again.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatBannerDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private var height by mutableIntStateOf(SHORT)

    /** The chat of a task on the main display at the largest font scale, [height] tall. */
    private fun show() {
        RuntimeEnvironment.setFontScale(LARGEST)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(WIDTH.dp, height.dp)) { ChatScreen(MAIN, actions, actions::openModels) }
            }
        }
        compose.waitForIdle()
    }

    /** The button in the dialog that closes it. */
    private fun closeButton() =
        compose.onAllNodes(hasText(context.getString(R.string.main_banner_close)) and hasAnyAncestor(isDialog()))

    /** Taps the banner on one line; what is wrong on the way, empty once the dialog is open. */
    private fun openFromOneLine(): List<String> {
        val more = compose.outsideDialog(context.getString(R.string.main_banner_more))
        if (more?.shownWhole() != true) return listOf("the banner is not on one line beside its details")
        compose.onAllNodes(hasText(context.getString(R.string.main_banner))).onFirst().performClick()
        compose.waitForIdle()
        return listOf("no dialog").takeIf { compose.dialogs() != 1 }.orEmpty()
    }

    private fun theDialogCanBeReadAndClosed(tall: Int) {
        height = tall
        show()
        val wrong =
            openFromOneLine().ifEmpty {
                val texts =
                    listOf(context.getString(R.string.main_banner), context.getString(R.string.main_reason_not_ready))
                        .mapNotNull { compose.unreadable(it) }
                val close = closeButton().fetchSemanticsNodes().singleOrNull()
                val closes = close?.let { hasClickAction().matches(it) && it.shownWhole() } == true
                texts + listOf("no whole button closes it: ${close?.boundsInRoot}").takeUnless { closes }.orEmpty()
            }

        assertEquals(emptyList<String>(), wrong)
        closeButton().onFirst().performClick()
        compose.waitForIdle()
        assertEquals("dialogs once closed", 0, compose.dialogs())
    }

    @Test
    @Config(qualifiers = "w360dp-h260dp")
    fun theDialogCanBeReadAndClosedOnAShortWindow() = theDialogCanBeReadAndClosed(SHORT)

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h260dp")
    fun theDialogCanBeReadAndClosedOnAShortWindowInChinese() = theDialogCanBeReadAndClosed(SHORT)

    @Test
    @Config(qualifiers = "w360dp-h340dp")
    fun theDialogCanBeReadAndClosedOnAWindowABitTaller() = theDialogCanBeReadAndClosed(LESS_SHORT)

    /** Once the keyboard is gone the banner shows whole again; the dialog opened from one line stays until closed. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theDialogStaysOpenOnceTheBannerShowsWhole() {
        height = SHORT
        show()
        assertEquals(emptyList<String>(), openFromOneLine())

        height = TALL
        compose.waitForIdle()
        val banner = compose.outsideDialog(context.getString(R.string.main_banner))
        val more = compose.outsideDialog(context.getString(R.string.main_banner_more))
        assertEquals(
            "banner whole, no details beside it, the dialog still open",
            listOf(true, false, 1),
            listOf(banner?.textLayout()?.hasVisualOverflow == false, more != null, compose.dialogs()),
        )

        closeButton().onFirst().performClick()
        compose.waitForIdle()
        assertEquals("dialogs once closed", 0, compose.dialogs())
    }

    /** "Details" stays on one line however narrow the banner, so the banner on one line is no taller. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theDetailsStayOnOneLineOnANarrowBanner() {
        RuntimeEnvironment.setFontScale(LARGEST)
        compose.setContent {
            MaterialTheme { Box(Modifier.width(NARROW.dp)) { MainBanner(MAIN_DISPLAY, compact = true) } }
        }
        compose.waitForIdle()

        val more = compose.outsideDialog(context.getString(R.string.main_banner_more))
        assertEquals("lines of the details", 1, more?.textLayout()?.lineCount)
    }
}

/** On the main display because the enhanced service is not ready. */
private val MAIN_DISPLAY = SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)

/** A task the computer started, on [MAIN_DISPLAY]. */
private val MAIN =
    TaskView(
        chat = ChatState(entries = listOf(ChatEntry.UserText("check the weather")), phase = Phase.Running(1, 1)),
        mainDisplay = MAIN_DISPLAY,
        origin = TaskOrigin.RUN,
    )

private fun ComposeContentTestRule.dialogs(): Int = onAllNodes(isDialog()).fetchSemanticsNodes().size

/** The placed node of [text] on the chat, not in a dialog; `null` when there is none. */
private fun ComposeContentTestRule.outsideDialog(text: String): SemanticsNode? =
    onAllNodes(hasText(text) and !hasAnyAncestor(isDialog()), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .singleOrNull { it.layoutInfo.isPlaced }

/** Whether the screen shows all of the height the node is laid out in. */
private fun SemanticsNode.shownWhole(): Boolean =
    layoutInfo.height > 0 && layoutInfo.height.toFloat() == boundsInRoot.height

/**
 * Why [text] in the dialog cannot be read, `null` when it can: it is not there, cut short, or not
 * all on the screen with nothing that scrolls it into view.
 */
private fun ComposeContentTestRule.unreadable(text: String): String? {
    val inDialog = hasText(text) and hasAnyAncestor(isDialog())
    val node = onAllNodes(inDialog, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
    val laid = node?.textLayout()
    return when {
        node == null || laid == null -> {
            "$text: not in the dialog"
        }

        laid.hasVisualOverflow -> {
            "$text: cut short to ${node.layoutInfo.height}px"
        }

        node.shownWhole() -> {
            null
        }

        onAllNodes(inDialog and hasAnyAncestor(hasScrollAction()), true).fetchSemanticsNodes().isEmpty() -> {
            "$text: ${node.boundsInRoot.height} of ${node.layoutInfo.height}px on the screen, nothing scrolls it"
        }

        else -> {
            onAllNodes(inDialog, useUnmergedTree = true).onFirst().performScrollTo()
            waitForIdle()
            "$text: not all on the screen once scrolled to".takeUnless {
                onAllNodes(inDialog, useUnmergedTree = true).fetchSemanticsNodes().single().shownWhole()
            }
        }
    }
}

private const val WIDTH = 360

/** Heights of the window with the keyboard open, at the largest font scale the banner is on one line. */
private const val SHORT = 260
private const val LESS_SHORT = 340
private const val TALL = 800

/** Narrower than "Details" at the largest font scale. */
private const val NARROW = 80
private const val LARGEST = 2f
