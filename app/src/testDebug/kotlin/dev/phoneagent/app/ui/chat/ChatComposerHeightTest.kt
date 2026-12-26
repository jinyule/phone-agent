package dev.phoneagent.app.ui.chat

import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.ui.chat.LowChat.Companion.LARGEST
import dev.phoneagent.app.ui.chat.LowChat.Companion.PROMPT
import dev.phoneagent.app.ui.chat.LowChat.Companion.RUNNING_ON_MAIN
import dev.phoneagent.app.ui.chat.LowChat.Companion.STOP_TOUCHES
import dev.phoneagent.app.ui.chat.LowChat.Companion.TALL
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The composer where the stop button leaves it no height: no touch reaches it, so one that misses
 * the stop button sends no draft and opens no keyboard, but it keeps the draft and the focus, what
 * is typed goes on into the draft, and it is back as it was once the height is.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatComposerHeightTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = RecordingChatActions()
    private val chat = LowChat(compose, actions)
    private val input = hasTestTag(ChatTags.INPUT)

    private lateinit var focus: FocusManager
    private lateinit var view: View

    /** Shows the chat, tall, with a draft in its composer, which has the focus. */
    private fun showWithDraft() {
        chat.show { content ->
            compose.setContent {
                focus = LocalFocusManager.current
                view = LocalView.current
                content()
            }
        }
        typeDraft()
    }

    private fun typeDraft() {
        compose.onAllNodes(input).onFirst().performTextInput(DRAFT)
        compose.waitForIdle()
    }

    /** The composer's draft, whether it has the focus, and whether it is on the chat. */
    private fun composer(): Triple<String?, Boolean, Boolean> {
        val config =
            compose
                .onAllNodes(input)
                .fetchSemanticsNodes()
                .single()
                .config
        return Triple(
            config.getOrNull(SemanticsProperties.EditableText)?.text,
            config.getOrNull(SemanticsProperties.Focused) == true,
            chat.placed(input) != null,
        )
    }

    private fun clearFocus() {
        compose.runOnUiThread { focus.clearFocus(true) }
        compose.waitForIdle()
    }

    /** Types [text] as the keyboard does; whether anything takes it. */
    private fun type(text: String): Boolean {
        val taken = compose.runOnUiThread { view.onCreateInputConnection(EditorInfo())?.commitText(text, 1) }
        compose.waitForIdle()
        return taken == true
    }

    /** From the middle of the stop button down to the chat's bottom, over all its width. */
    @Test
    fun noTouchReachesTheComposerWithoutHeight() {
        showWithDraft()
        clearFocus()
        val wrong =
            listOf(1f, LARGEST).flatMap { fontScale ->
                chat.scale = fontScale
                val (stop, line) = chat.measured()
                listOf(
                    RUNNING_ON_MAIN to stop,
                    RUNNING_ON_MAIN to stop + line,
                    RUNNING_ON_MAIN.confirming(PROMPT) to stop,
                    // The height past the stop button and the banner's line is the confirmation's.
                    RUNNING_ON_MAIN.confirming(PROMPT) to stop + line + STRIP,
                ).flatMap { (shown, tall) ->
                    chat.at(tall, shown)
                    val on = chat.stop()
                    val cell = "scale $fontScale height $tall stop $on"
                    val touched =
                        COLUMNS
                            .flatMap { x ->
                                (on.center.y.toInt() until tall).map { x to it }
                            }.mapNotNull { (x, y) ->
                                chat.touch(x, y.toFloat())
                                val focused = composer().second
                                val sent = actions.sent.toList()
                                actions.sent.clear()
                                // As before for the next touch.
                                if (sent.isNotEmpty()) typeDraft()
                                if (composer().second) clearFocus()
                                "$cell: a touch at $x, $y sends $sent, focuses $focused".takeIf {
                                    sent.isNotEmpty() ||
                                        focused
                                }
                            }
                    val stops = chat.stopsTaken()
                    val there = "$cell: composer ${composer()}, $stops stops"
                    touched +
                        listOfNotNull(
                            there.takeUnless { composer() == Triple(DRAFT, false, false) && stops == STOP_TOUCHES },
                        )
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun onlyPaddingLeftTakesNoTouchAndOneRowOfContentIsEnoughToSend() {
        chat.scale = LARGEST
        showWithDraft()
        clearFocus()
        val shown = RUNNING_ON_MAIN.copy(mainDisplay = null).confirming(PROMPT)
        val send = hasTestTag(ChatTags.SEND)
        for ((height, row) in PADDING_ONLY) {
            chat.at(height, shown)
            val stop = chat.stop()
            assertEquals(row, height - stop.bottom.toInt())
            chat.touch(INPUT_X, stop.bottom + HALF_PIXEL)
            val focused = composer().second
            chat.touch(stop.center.x, stop.bottom + HALF_PIXEL)
            assertEquals("sent with $row dp", emptyList<String>(), actions.sent)
            assertEquals("focus with $row dp", false, focused)
            assertEquals("draft, focus, placed with $row dp", Triple(DRAFT, false, false), composer())
            assertEquals(null, chat.placed(send))
        }

        chat.at(ONE_PIXEL, shown)
        assertEquals(BOTTOM_PADDING + 1, ONE_PIXEL - chat.stop().bottom.toInt())
        compose.onAllNodes(input).onFirst().performTextInput("a")
        compose.waitForIdle()
        val button = checkNotNull(chat.placed(send)).boundsInRoot
        assertEquals(1f, button.height)
        chat.touch(button.center.x, button.center.y)
        assertEquals(listOf(DRAFT + "a"), actions.sent)
    }

    @Test
    fun theComposerWithoutHeightKeepsItsDraftAndFocusAndTakesWhatIsTyped() {
        chat.scale = LARGEST
        showWithDraft()
        val (stop, _) = chat.measured()
        val before = composer()

        chat.at(stop, RUNNING_ON_MAIN.confirming(PROMPT))
        val without = composer()
        val taken = type("a")
        val typed = composer()
        chat.at(PADDING_ONLY.last().first, RUNNING_ON_MAIN.copy(mainDisplay = null).confirming(PROMPT))
        assertEquals("only padding", Triple(DRAFT + "a", true, false), composer())
        chat.at(TALL)
        val back = composer()
        val takenBack = type("b")

        assertEquals(
            "draft, focus, on the chat: before, without height, typed to, with it back, typed to",
            listOf(
                Triple(DRAFT, true, true),
                Triple(DRAFT, true, false),
                Triple(DRAFT + "a", true, false),
                Triple(DRAFT + "a", true, true),
                Triple(DRAFT + "ab", true, true),
            ),
            listOf(before, without, typed, back, composer()),
        )
        assertEquals("typing taken, without height, with it back", true to true, taken to takenBack)
        assertEquals("sent", emptyList<String>(), actions.sent)
    }
}

private const val DRAFT = "draft"

/** Over the width of the composer: its text field, its button, both sides of the stop button. */
private val COLUMNS = listOf(20f, 90f, 160f, 230f, 290f, 340f)

/** What a confirmation has of the height, in dp. */
private const val STRIP = 12

/** At twice the font size, chat heights and the space they leave for the composer, in dp. */
private const val BOTTOM_PADDING = 8
private val PADDING_ONLY = listOf(82 to 1, 93 to BOTTOM_PADDING)
private const val ONE_PIXEL = 94
private const val INPUT_X = 90f
private const val HALF_PIXEL = 0.5f
