package dev.phoneagent.app.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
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
import kotlin.math.abs

/**
 * A line along the bottom edge of the prompts' area marks that there is more below, on the pixels
 * the user sees: a card may be cut between two of its lines and look whole, its buttons missing.
 * An arrow down is above the line's end.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatMoreBelowTest {
    @get:Rule
    val compose = createComposeRule()

    private val chat = LowChat(compose, RecordingChatActions())
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val area = hasScrollAction() and hasAnyDescendant(hasText(context.getString(R.string.confirm_title)))

    /** Where the prompts' area is. */
    private fun on(): Rect = checkNotNull(chat.placed(area)).boundsInRoot

    /** The chat as the user sees it. */
    private fun pixels(): Bitmap =
        compose
            .onAllNodes(isRoot())
            .onFirst()
            .captureToImage()
            .asAndroidBitmap()

    /** Whether the two lowest rows of the prompts' area are the mark's color all along. */
    private fun marked(): Boolean {
        val on = on()
        val shown = pixels()
        val rows = on.bottom.toInt() - MARK until on.bottom.toInt()
        return rows.all { y -> (on.left.toInt() until on.right.toInt()).all { x -> shown.getPixel(x, y) == COLOR } }
    }

    private fun scrollBy(px: Float) {
        compose.onAllNodes(area).onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, px) }
        compose.waitForIdle()
    }

    @Test
    fun aLineMarksThatThereIsMoreBelowUntilScrolledToTheEnd() {
        chat.show()
        val seen =
            SCALES.map { fontScale ->
                chat.scale = fontScale
                chat.at(SHORT, RUNNING_ON_MAIN)
                chat.at(SHORT, RUNNING_ON_MAIN.confirming(PROMPT))
                val top = marked()
                scrollBy(1f)
                val onTheWay = marked()
                scrollBy(FAR)
                listOf(top, onTheWay, marked())
            }

        assertEquals("marked at the top, on the way, at the end", SCALES.map { listOf(true, true, false) }, seen)
    }

    @Test
    fun noLineWhereAllOfThePromptShows() {
        chat.show()
        chat.at(TALL, RUNNING_ON_MAIN.confirming(PROMPT))

        assertEquals("marked", false, marked())
    }

    /** The arrow above the line is at the end of the area, on the left where the text runs from the right. */
    @Test
    fun anArrowIsAboveTheLinesEnd() {
        chat.show()
        chat.at(SHORT, RUNNING_ON_MAIN.confirming(PROMPT))
        val seen =
            listOf(LayoutDirection.Ltr, LayoutDirection.Rtl).map { direction ->
                chat.direction = direction
                compose.waitForIdle()
                val on = on()
                val shown = pixels()
                val y = on.bottom.toInt() - TIP_ABOVE
                // Both sides of the tip, which is between two pixels.
                listOf(on.left.toInt() + TIP_IN, on.right.toInt() - TIP_IN).map { x ->
                    listOf(shown.getPixel(x - 1, y), shown.getPixel(x, y)).all(::nearlyMark)
                }
            }

        assertEquals(
            "a tip at the left, at the right: with text from the left, from the right",
            listOf(listOf(false, true), listOf(true, false)),
            seen,
        )
    }
}

/** The mark's color. */
private val COLOR = lightColorScheme().onSurfaceVariant.toArgb()

/** Whether [pixel] is the mark's color but for what smoothing a slanted line's edges makes of it. */
private fun nearlyMark(pixel: Int): Boolean =
    listOf(Color::red, Color::green, Color::blue).all { abs(it(pixel) - it(COLOR)) <= SMOOTHED }

/** What smoothing may change of a channel inside the arrow; the card's color is a hundred and more away. */
private const val SMOOTHED = 4

/** How far the arrow's tip is above the area's bottom edge, and in from its end, in px. */
private const val TIP_ABOVE = 7
private const val TIP_IN = 6

/** How tall the mark's line is, in px. */
private const val MARK = 2

/** Further than any prompt is tall, in px. */
private const val FAR = 10_000f
