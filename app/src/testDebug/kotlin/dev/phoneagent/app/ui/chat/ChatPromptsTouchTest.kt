package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.ui.chat.LowChat.Companion.LARGEST
import dev.phoneagent.app.ui.chat.LowChat.Companion.PROMPT
import dev.phoneagent.app.ui.chat.LowChat.Companion.RUNNING_ON_MAIN
import dev.phoneagent.app.ui.chat.LowChat.Companion.SHORT
import dev.phoneagent.app.ui.chat.LowChat.Companion.STOP_TOUCHES
import dev.phoneagent.core.agent.UserReply
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A confirmation is answered only by a touch on what shows of its buttons, inside the prompts'
 * area: a touch outside the area, on the status text or the banner, is no answer, however low the
 * area is and however near the buttons are scrolled to its edge.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatPromptsTouchTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = RecordingChatActions()
    private val chat = LowChat(compose, actions)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val area = hasScrollAction() and hasAnyDescendant(hasText(context.getString(R.string.confirm_title)))

    private val viewport: Rect get() = checkNotNull(chat.placed(area)).boundsInRoot

    private fun button(text: Int) = hasText(context.getString(text)) and hasClickAction()

    /** The chat [tall] dp tall with the confirmation of [shown] anew, its buttons taking answers. */
    private fun confirm(
        tall: Int,
        shown: TaskView,
    ) {
        chat.at(tall, RUNNING_ON_MAIN.copy(mainDisplay = shown.mainDisplay))
        chat.at(tall, shown)
        compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
        compose.waitForIdle()
    }

    /** What a touch at [x], [y] answers; closes the banner's dialog where the touch opened it. */
    private fun answersAt(
        x: Float,
        y: Float,
    ): List<UserReply> {
        actions.answers.clear()
        chat.touch(x, y)
        if (chat.dialogs() > 0) chat.closeDialog()
        return actions.answers.map { it.second }
    }

    /** The touches in and near the prompts' area, on the columns of both buttons, that do not do what shows there. */
    private fun wrongTouches(cell: String): List<String> {
        val on = viewport
        return BUTTONS.flatMap { (text, answer) ->
            val shown = checkNotNull(chat.placed(button(text))) { "$cell: no $answer" }.boundsInRoot
            val near = (1..NEAR).flatMap { listOf(on.top - it, on.bottom + it - 1) }.filter { it >= 0f }
            val inside = listOf(shown.top, shown.center.y, shown.bottom - 1f)
            val touched =
                near.map { it to emptyList<UserReply>() } + inside.map { it to listOf(answer) }
            touched.mapNotNull { (y, expected) ->
                val taken = answersAt(shown.center.x, y)
                "$cell, area $on, $answer shows $shown: a touch at $y answers $taken".takeUnless { taken == expected }
            }
        }
    }

    /**
     * A strip of the area, lower than a touch target, with the buttons scrolled into it. The stop
     * button and the banner take the touches on them as ever.
     */
    @Test
    fun onlyTouchesInsideALowStripOfThePromptsAnswer() {
        chat.show()
        val wrong =
            listOf(1f, LARGEST).flatMap { fontScale ->
                chat.scale = fontScale
                val (stop, line) = chat.measured()
                VIEWS.flatMap { shown -> STRIPS.map { shown to it } }.flatMap { (shown, strip) ->
                    val banner = shown.mainDisplay != null
                    confirm(stop + strip + if (banner) line else 0, shown.confirming(PROMPT))
                    compose.onAllNodes(button(R.string.confirm_approve)).onFirst().performScrollTo()
                    compose.waitForIdle()
                    val cell = "scale $fontScale, strip $strip, banner $banner"
                    val touches = wrongTouches(cell)
                    val stops = chat.stopsTaken()
                    chat.banner()?.let { chat.touch(it.center.x, it.center.y) }
                    val dialogs = chat.dialogs()
                    if (dialogs > 0) chat.closeDialog()
                    val rest =
                        "$cell: area $viewport, $stops stops, $dialogs dialogs".takeUnless {
                            viewport.height.toInt() == strip && stops == STOP_TOUCHES && dialogs == if (banner) 1 else 0
                        }
                    touches + listOfNotNull(rest)
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    /** Scroll the buttons to show [rows] at the given edge, leaving problems below so they can pass the top. */
    private fun scrollToEdge(
        shown: TaskView,
        rows: Int,
        atBottom: Boolean,
    ) {
        confirm(SHORT, shown.confirming(PROMPT).copy(problem = TaskProblem.NO_MODEL, displayLost = true))
        val on = viewport
        val approve = checkNotNull(chat.placed(button(R.string.confirm_approve)))
        val top = approve.positionInRoot.y
        val by = if (atBottom) top - (on.bottom - rows) else top + approve.size.height - (on.top + rows)
        compose.onAllNodes(area).onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, by) }
        compose.waitForIdle()
    }

    /** A button outside the viewport or entirely under its line cannot take a tap from inside the viewport. */
    @Test
    fun hiddenButtonsTakeNoAnswersBeforeOrAfterScrolling() {
        chat.show()
        val wrong = mutableListOf<String>()

        fun checkHidden(
            rows: Int,
            atBottom: Boolean,
        ) {
            val on = viewport
            for ((text, reply) in BUTTONS) {
                val node = checkNotNull(chat.placed(button(text)))
                val x = node.positionInRoot.x + node.size.width / 2f
                assertEquals("$reply at $on", rows.toFloat(), node.boundsInRoot.height)
                for (distance in EDGE_DISTANCES) {
                    val y = if (atBottom) on.bottom - distance else on.top + distance
                    val answers = answersAt(x, y)
                    if (answers.isNotEmpty()) wrong += "$x,$y in $on, $rows rows of $reply, answered $answers"
                }
            }
        }

        for (shown in VIEWS) {
            val flush = if (shown.mainDisplay == null) WITHOUT_BANNER else WITH_BANNER
            for (tall in flush - GAP..flush) {
                confirm(tall, shown.confirming(PROMPT))
                checkHidden(0, atBottom = true)
            }
        }
        scrollToEdge(RUNNING_ON_MAIN, 0, atBottom = false)
        checkHidden(0, atBottom = false)
        for (rows in 0..2) {
            scrollToEdge(RUNNING_ON_MAIN, rows, atBottom = true)
            checkHidden(rows, atBottom = true)
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aTapThatStopsScrollingDoesNotAnswer() {
        chat.scale = LARGEST
        chat.show()
        scrollToEdge(RUNNING_ON_MAIN, 0, atBottom = true)
        val root = compose.onAllNodes(isRoot()).onFirst()
        val approve = { checkNotNull(chat.placed(button(R.string.confirm_approve))) }
        val start = Offset(DRAG_X, viewport.bottom - 1f)
        compose.mainClock.autoAdvance = false
        root.performTouchInput { swipe(start, start - Offset(0f, TARGET), SWIPE_MS) }
        compose.mainClock.advanceTimeByFrame()
        val first = approve().positionInRoot.y
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val moving = approve().boundsInRoot
        assertEquals("button moving up", true, moving.top < first && moving.height > 0f)
        root.performTouchInput { click(moving.center) }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("answers while scrolling", 0, actions.answers.size)
        val still = approve().boundsInRoot
        assertEquals(listOf(UserReply.Approve), answersAt(still.center.x, still.center.y))
    }

    /** An area taller than a touch target, a few rows of the buttons showing at its bottom edge, or at its top edge. */
    @Test
    fun onlyTheRowsOfAButtonThatShowAtAnEdgeOfThePromptsAnswer() {
        chat.show()
        val wrong =
            listOf(1f, LARGEST).flatMap { fontScale ->
                chat.scale = fontScale
                VIEWS
                    .flatMap { shown -> ROWS.flatMap { listOf(Triple(shown, it, true), Triple(shown, it, false)) } }
                    .flatMap { (shown, rows, atBottom) ->
                        scrollToEdge(shown, rows, atBottom)
                        val on = viewport
                        val shows = checkNotNull(chat.placed(button(R.string.confirm_approve))).boundsInRoot
                        val edge = if (atBottom) shows.bottom == on.bottom else shows.top == on.top
                        val cell = "scale $fontScale, banner ${shown.mainDisplay != null}, $rows rows, bottom $atBottom"
                        val set =
                            "$cell: $shows in $on".takeUnless {
                                edge && shows.height.toInt() == rows &&
                                    on.height >= TARGET
                            }
                        listOfNotNull(set) + wrongTouches(cell)
                    }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    /** A drag that begins beside a low strip of the area scrolls it: only taps are kept to the inside. */
    @Test
    fun aDragBegunBesideALowStripScrollsIt() {
        chat.show()
        val (stop, line) = chat.measured()
        confirm(stop + line + STRIPS.first(), RUNNING_ON_MAIN.confirming(PROMPT))
        val on = viewport
        val title = { checkNotNull(chat.placed(hasText(context.getString(R.string.confirm_title)))).positionInRoot.y }
        val before = title()
        compose.onAllNodes(isRoot()).onFirst().performTouchInput {
            swipe(Offset(DRAG_X, on.bottom + 2f), Offset(DRAG_X, on.bottom - DRAGGED))
        }
        compose.waitForIdle()

        assertEquals("title moved up, answers", true to 0, (title() < before) to actions.answers.size)
    }

    /** The guard itself, on something small on both axes that shows a part of what takes taps in it. */
    @Test
    fun aTapIsKeptOutOnEachSideOfWhatIsGuarded() {
        var taps = 0
        compose.setContent {
            Box(Modifier.size(SPACE.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(SMALL.dp).dropTapsBegunOutside().clipToBounds()) {
                    Box(Modifier.requiredSize(SPACE.dp).clickable { taps++ })
                }
            }
        }
        val first = (SPACE - SMALL) / 2f
        val end = first + SMALL
        val last = end - 1f
        val middle = SPACE / 2f
        val tapped = { places: List<Pair<Float, Float>> ->
            places.map { (x, y) ->
                taps = 0
                chat.touch(x, y)
                taps
            }
        }

        fun edges(
            low: Float,
            high: Float,
        ) = tapped(listOf(low to middle, high to middle, middle to low, middle to high))

        assertEquals(
            "taps on the first and the last column, the first and the last row",
            listOf(1, 1, 1, 1),
            edges(first, last),
        )
        assertEquals(
            "taps just outside of them",
            listOf(0, 0, 0, 0),
            edges(first - 1, end),
        )
        assertEquals("a fraction inside", listOf(1, 1, 1, 1), edges(first + FRACTION, end - FRACTION))
        assertEquals("a fraction outside", listOf(0, 0, 0, 0), edges(first - FRACTION, end + FRACTION))
    }
}

/** On the main display, under its banner, and not. */
private val VIEWS = listOf(RUNNING_ON_MAIN, RUNNING_ON_MAIN.copy(mainDisplay = null))

private val BUTTONS = listOf(R.string.confirm_approve to UserReply.Approve, R.string.confirm_reject to UserReply.Reject)

/** Past the card's arming, with room for the frames. */
private const val ARMED_AFTER_MS = CARD_ARMING_MS + 100L

/** Heights of the prompts' area lower than a touch target, in dp. */
private val STRIPS = listOf(4, 8, 12)

/** How many rows of a button show at an edge, in dp. */
private val ROWS = listOf(3, 6, 12)

/** How far outside the area is touched, in dp: half a touch target, the furthest that could reach a button. */
private const val NEAR = 24

/** The height of a touch target, in dp. */
private const val TARGET = 48f

/** What is guarded, lower and narrower than a touch target, and the room around it, in dp. */
private const val SMALL = 10
private const val SPACE = 60

/** Where the drag is, on the status text, and how far above the strip it goes, in dp. */
private const val DRAG_X = 90f
private const val DRAGGED = 60f
private const val SWIPE_MS = 90L

/** Heights where the buttons start at the bottom edge of the prompts, before scrolling, in dp. */
private const val WITHOUT_BANNER = 416
private const val WITH_BANNER = 560
private const val GAP = 3
private val EDGE_DISTANCES = listOf(0.5f, 1.5f, 2.5f)
private const val FRACTION = 0.25f
