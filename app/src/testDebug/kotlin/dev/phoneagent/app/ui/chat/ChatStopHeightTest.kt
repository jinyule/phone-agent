package dev.phoneagent.app.ui.chat

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.ui.chat.LowChat.Companion.LARGEST
import dev.phoneagent.app.ui.chat.LowChat.Companion.PROMPT
import dev.phoneagent.app.ui.chat.LowChat.Companion.RUNNING_ON_MAIN
import dev.phoneagent.app.ui.chat.LowChat.Companion.SCALES
import dev.phoneagent.app.ui.chat.LowChat.Companion.STOP_TOUCHES
import dev.phoneagent.app.ui.chat.LowChat.Companion.TALL
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The stop button in a chat with hardly any height left (the keyboard open under a large font, in
 * landscape or beside another app): wherever the chat is as tall as the button, it is as tall as on
 * a tall screen, and a touch anywhere on it stops the task.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatStopHeightTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = RecordingChatActions()
    private val chat = LowChat(compose, actions)

    @Test
    fun theStopButtonIsWholeAndStopsWhereverTheChatIsAsTallAsIt() {
        chat.show()
        val wrong =
            SCALES.flatMap { fontScale ->
                chat.scale = fontScale
                val (button, line) = chat.measured()
                chat.at(TALL)
                val whole = chat.stop().height
                val edges = listOf(button, button + 1, button + line - 1, button + line)
                val heights = (edges + LOW.filter { it > button }).distinct()
                VIEWS.flatMap { shown -> heights.map { shown to it } }.mapNotNull { (shown, tall) ->
                    chat.at(tall, shown)
                    val on = chat.stop()
                    val taken = chat.stopsTaken()
                    val right = on.height == whole && on.top >= 0f && on.bottom <= tall && taken == STOP_TOUCHES
                    val waiting = if (shown.chat?.waitingFor == null) "" else ", waiting"
                    val banner = if (shown.mainDisplay == null) "" else ", on main"
                    "scale $fontScale height $tall$waiting$banner: stop $on of $whole, $taken stops, ${chat.dialogs()} dialogs"
                        .takeUnless { right && chat.dialogs() == 0 }
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    /**
     * Where the chat is lower than the stop button, the button takes all of the height there is,
     * and no banner is there to be touched.
     */
    @Test
    fun theStopButtonTakesAllTheHeightWhereTheChatIsLowerThanIt() {
        chat.scale = LARGEST
        chat.show()
        val seen =
            listOf(LOWER, LOWEST).map { tall ->
                chat.at(tall, RUNNING_ON_MAIN.confirming(PROMPT))
                Triple(chat.stop().height.toInt(), chat.stopsTaken(), chat.banner())
            }

        assertEquals(listOf(Triple(LOWER, STOP_TOUCHES, null), Triple(LOWEST, STOP_TOUCHES, null)), seen)
    }
}

/** Running or waiting for an approval, with the main display's banner or without. */
private val VIEWS =
    listOf(RUNNING_ON_MAIN, RUNNING_ON_MAIN.copy(mainDisplay = null)).flatMap { listOf(it, it.confirming(PROMPT)) }

/** Heights a keyboard leaves in landscape or in a split window, in dp. */
private val LOW = listOf(60, 64, 100, 140, 180, 220)

/** Lower than the stop button at the largest font scale, in dp. */
private const val LOWER = 42
private const val LOWEST = 22
