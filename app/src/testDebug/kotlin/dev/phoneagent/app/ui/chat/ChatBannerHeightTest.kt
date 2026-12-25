package dev.phoneagent.app.ui.chat

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.ui.chat.LowChat.Companion.LARGEST
import dev.phoneagent.app.ui.chat.LowChat.Companion.PROMPT
import dev.phoneagent.app.ui.chat.LowChat.Companion.RUNNING_ON_MAIN
import dev.phoneagent.app.ui.chat.LowChat.Companion.SCALES
import dev.phoneagent.app.ui.chat.LowChat.Companion.SHORT
import dev.phoneagent.app.ui.chat.LowChat.Companion.TALL
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The main display's banner where the chat has hardly any height: it has its whole line where there
 * is height for that and the stop button; where there is not it gives way to the button, cut above
 * it, down to nothing, and is back as it was, its dialog too, once the height is.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatBannerHeightTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = RecordingChatActions()
    private val chat = LowChat(compose, actions)

    /**
     * None of the banner where the chat is as tall as the stop button, then what is above the button,
     * cut to it, the space around its text going first, until its line fits; there it shows as on a
     * taller screen, "Details" beside it. A touch on it opens its dialog, and none does where it is
     * not there.
     */
    @Test
    fun theBannerHasItsLineWhereItFitsAboveTheStopButtonAndWhatIsLeftWhereNot() {
        chat.show()
        val wrong =
            SCALES.flatMap { fontScale ->
                chat.scale = fontScale
                val (button, line) = chat.measured()
                val usual = chat.bannerTexts() + chat.banner()
                listOf(0, 1, line / 2, line - 1, line, line + 1).mapNotNull { over ->
                    chat.at(button + over, RUNNING_ON_MAIN.confirming(PROMPT))
                    val shown = chat.bannerTexts() + chat.banner()
                    val stop = chat.stop()
                    val text = minOf(checkNotNull(usual.first()).height, over.toFloat())
                    val right =
                        when {
                            over == 0 -> {
                                shown.all { it == null }
                            }

                            over < line -> {
                                (shown.first()?.height ?: 0f) >= text - ROUNDED &&
                                    shown.all { it != null && it.bottom <= stop.top }
                            }

                            else -> {
                                shown == usual
                            }
                        }
                    // On the banner's middle; where it is not there, on the top of the chat beside the stop button.
                    chat.touch(TOUCH_X, minOf(over, line) / 2f)
                    val opened = chat.dialogs()
                    if (opened > 0) chat.closeDialog()
                    // One dp of it is as good as none, and may open nothing.
                    val opens = opened == minOf(over, 1) || over == 1
                    "scale $fontScale, $over of $line above the stop button $stop: $shown, usually $usual, $opened dialogs"
                        .takeUnless { right && opens }
                }
            }

        assertEquals(emptyList<String>(), wrong)
        assertEquals("stops by touches on the banner", 0, actions.stops)
    }

    /** With the height back (the keyboard closed) the banner is at once on one line, or whole. */
    @Test
    fun theBannerIsBackOnceTheHeightIs() {
        chat.scale = LARGEST
        chat.show()
        val (button, _) = chat.measured()
        val line = chat.bannerTexts()
        chat.at(TALL)
        val whole = chat.bannerTexts()

        chat.at(button)
        val gone = chat.bannerTexts()
        chat.at(SHORT)
        val back = chat.bannerTexts()
        chat.at(button)
        chat.at(TALL)

        assertEquals(
            "no banner, its line, then whole",
            listOf(listOf(null, null), line, whole),
            listOf(gone, back, chat.bannerTexts()),
        )
    }

    /** Its dialog open, the banner may lose all its height and get it back: the dialog stays open until closed. */
    @Test
    fun theBannersDialogStaysOpenWhileTheBannerHasNoHeight() {
        chat.scale = LARGEST
        chat.show()
        val (button, _) = chat.measured()
        val on = checkNotNull(chat.banner())
        chat.touch(on.center.x, on.center.y)
        val opened = chat.dialogs()

        chat.at(button)
        val without = chat.dialogs() to chat.banner()
        chat.at(SHORT)
        val back = chat.dialogs()
        chat.closeDialog()

        assertEquals(
            "dialogs once touched, without a banner, with it back",
            listOf(1, 1 to null, 1),
            listOf(opened, without, back),
        )
        assertEquals("dialogs once closed", 0, chat.dialogs())
    }
}

/** On the banner's text, left of the stop button. */
private const val TOUCH_X = 60f

/** What cutting the banner to an odd height may cost its text, in px. */
private const val ROUNDED = 1f
