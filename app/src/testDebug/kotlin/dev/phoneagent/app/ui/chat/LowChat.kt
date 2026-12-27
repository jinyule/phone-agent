package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.robolectric.shadows.ShadowDialog

/**
 * The chat on a 360dp-wide phone whose height and font scale the test changes, touched where things
 * are. Heights are in px, to be read in a window with one px a dp.
 */
internal class LowChat(
    private val compose: ComposeContentTestRule,
    private val actions: RecordingChatActions,
) {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private var view by mutableStateOf(RUNNING_ON_MAIN)
    private var height by mutableIntStateOf(TALL)
    var scale: Float by mutableFloatStateOf(1f)
    var direction: LayoutDirection by mutableStateOf(LayoutDirection.Ltr)

    /** Shows the chat through [setContent]. */
    fun show(setContent: (@Composable () -> Unit) -> Unit = compose::setContent) {
        setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, scale),
                LocalLayoutDirection provides direction,
            ) {
                MaterialTheme {
                    Box(Modifier.size(WIDTH.dp, height.dp)) { ChatScreen(view, actions, actions::openModels) }
                }
            }
        }
        compose.waitForIdle()
    }

    /** The chat [tall] dp tall, of [shown]. */
    fun at(
        tall: Int,
        shown: TaskView = view,
    ) {
        height = tall
        view = shown
        compose.waitForIdle()
    }

    /** The node of [matcher] on the chat, not in a dialog, where it is placed. */
    fun placed(
        matcher: SemanticsMatcher,
        unmerged: Boolean = false,
    ): SemanticsNode? =
        compose
            .onAllNodes(matcher and !hasAnyAncestor(isDialog()), unmerged)
            .fetchSemanticsNodes()
            .singleOrNull { it.layoutInfo.isPlaced }

    fun stop(): Rect = checkNotNull(placed(hasTestTag(ChatTags.STOP))).boundsInRoot

    /** The main display's banner on one line; `null` where it is not there. */
    fun banner(): Rect? = placed(hasText(context.getString(R.string.main_banner)) and hasClickAction())?.boundsInRoot

    /** Where the banner's text and "Details" are on the chat. */
    fun bannerTexts(): List<Rect?> =
        listOf(R.string.main_banner, R.string.main_banner_more).map { text ->
            placed(hasText(context.getString(text)), unmerged = true)?.boundsInRoot
        }

    fun dialogs(): Int = compose.onAllNodes(isDialog()).fetchSemanticsNodes().size

    fun closeDialog() {
        compose.onAllNodes(hasText(context.getString(R.string.main_banner_close))).onFirst().performClick()
        compose.waitForIdle()
        // Robolectric keeps every shown dialog and its themes until the test ends.
        ShadowDialog.reset()
    }

    fun touch(
        x: Float,
        y: Float,
    ) {
        compose.onAllNodes(isRoot()).onFirst().performTouchInput { click(Offset(x, y)) }
        compose.waitForIdle()
    }

    /** Touches the stop button in its middle and inside its top and bottom edges; how many of them it took. */
    fun stopsTaken(): Int {
        val before = actions.stops
        val on = stop()
        listOf(on.center.y, on.top + 1f, on.bottom - 1f).forEach { touch(on.center.x, it) }
        return actions.stops - before
    }

    /**
     * What the stop button and the banner on one line take of the height at the current font scale,
     * each with the least height of what takes a touch; leaves the chat [SHORT], waiting for an approval.
     */
    fun measured(): Pair<Int, Int> {
        at(TALL, RUNNING_ON_MAIN)
        val button = maxOf(TOUCH_TARGET, stop().height.toInt())
        at(SHORT, RUNNING_ON_MAIN.confirming(PROMPT))
        val line = checkNotNull(banner()) { "no banner on one line" }
        return button to maxOf(TOUCH_TARGET, line.height.toInt()) + BANNER_SPACE
    }

    companion object {
        const val TALL: Int = 640

        /** At any font scale the banner is on one line here under a confirmation. */
        const val SHORT: Int = 260
        const val LARGEST: Float = 2f

        /** The touches [stopsTaken] makes. */
        const val STOP_TOUCHES: Int = 3
        private const val WIDTH = 360

        /** The least height of what takes a touch, in dp. */
        private const val TOUCH_TARGET = 48

        /** The space above and below the banner's line, in dp. */
        private const val BANNER_SPACE = 8
        val SCALES: List<Float> = listOf(1f, 1.3f, 1.5f, LARGEST)
        val PROMPT: PromptId = PromptId("prompt-1")

        /** A task running on the main display, because the enhanced service is not ready. */
        val RUNNING_ON_MAIN: TaskView =
            TaskView(
                chat = ChatState(phase = Phase.Running(1, 1)),
                mainDisplay = SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY),
                task = TaskId("task-a"),
            )
    }
}
