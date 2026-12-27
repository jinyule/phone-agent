package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.ui.chat.LowChat.Companion.LARGEST
import dev.phoneagent.app.ui.chat.LowChat.Companion.PROMPT
import dev.phoneagent.app.ui.chat.LowChat.Companion.RUNNING_ON_MAIN
import dev.phoneagent.app.ui.chat.LowChat.Companion.SHORT
import dev.phoneagent.app.ui.chat.LowChat.Companion.STOP_TOUCHES
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A confirmation the chat has no height for, the stop button taking what there is: once there is
 * height again it shows from its top and takes no answer at first, as when it first showed.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatPromptsHeightTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = RecordingChatActions()
    private val chat = LowChat(compose, actions)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val approve = hasText(context.getString(R.string.confirm_approve)) and hasClickAction()

    /** Whether "Allow" is enabled. */
    private fun allows(): Boolean {
        val button = compose.onAllNodes(approve).fetchSemanticsNodes().single()
        return SemanticsProperties.Disabled !in button.config
    }

    private fun titleShown(): Boolean {
        val title = chat.placed(hasText(context.getString(R.string.confirm_title)))
        return (title?.boundsInRoot?.height ?: 0f) > 0f
    }

    private fun waitToBeArmed() {
        compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
        compose.waitForIdle()
    }

    /** It was scrolled to its buttons, which took answers; meanwhile a touch on the stop button stops. */
    @Test
    fun aConfirmationLeftWithoutHeightShowsFromItsTopAndIsArmedAnewOnceItIsBack() {
        chat.scale = LARGEST
        chat.show()
        val (button, line) = chat.measured()
        compose.onAllNodes(approve).onFirst().performScrollTo()
        waitToBeArmed()
        val before = listOf(allows(), titleShown())

        chat.at(button + line)
        val stop = chat.stop().height.toInt()
        val stops = chat.stopsTaken()
        waitToBeArmed()
        val without = listOf(allows(), titleShown())
        val leftThere = chat.placed(approve)
        chat.at(SHORT)
        val back = listOf(allows(), titleShown())
        waitToBeArmed()

        assertEquals("\"Allow\" on the chat without height", null, leftThere)
        assertEquals("the stop button's height, stops", button to STOP_TOUCHES, stop to stops)
        assertEquals(
            "takes an answer, shows its title: scrolled to its buttons, without height, with it back",
            listOf(listOf(true, false), listOf(false, false), listOf(false, true)),
            listOf(before, without, back),
        )
        assertEquals("takes an answer a while after", true, allows())
        assertEquals("answers", emptyList<Any>(), actions.answers)
    }

    /** One that came while there was no height for it takes no answer until a while after it shows. */
    @Test
    fun aConfirmationThatCameWithoutHeightIsArmedOnceItShows() {
        chat.scale = LARGEST
        chat.show()
        val (button, line) = chat.measured()
        chat.at(button + line, RUNNING_ON_MAIN)
        chat.at(button + line, RUNNING_ON_MAIN.confirming(PROMPT))
        waitToBeArmed()
        val without = allows()
        chat.at(SHORT)
        val first = allows()
        waitToBeArmed()

        assertEquals(
            "without height, at first, a while after",
            listOf(false, false, true),
            listOf(without, first, allows()),
        )
    }
}

/** Past the card's arming, with room for the frames. */
private const val ARMED_AFTER_MS = CARD_ARMING_MS + 100L
