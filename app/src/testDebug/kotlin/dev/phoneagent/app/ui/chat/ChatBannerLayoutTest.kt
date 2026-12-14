package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.Density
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The chat's banners on a 360dp-wide phone, with real text layout. A task the computer started
 * runs on the main display, whose banner stays fixed above the conversation; when it runs
 * unattended too, that banner is at the top of the conversation. Whatever the height left (the
 * keyboard open) and the font scale, the unattended banner takes nothing from the composer and the
 * stop button: they keep the size they have with the main display's banner alone, the composer
 * whole on the screen and the stop button on it. Both banners are still there to read.
 * Robolectric's fonts are not the device's, so sizes are compared between screens, not with numbers.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatBannerLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private var view by mutableStateOf(TaskView())
    private var height by mutableIntStateOf(TALLEST)
    private var scale by mutableFloatStateOf(1f)

    /** A task the computer started, running on the main display, unattended when [unattended]. */
    private fun running(
        unattended: Boolean,
        entries: List<ChatEntry> = listOf(ChatEntry.UserText("check the weather")),
    ) = TaskView(
        chat = ChatState(entries = entries, phase = Phase.Running(1, 1), unattended = unattended),
        mainDisplay = SurfacePlan.Main(null),
        origin = TaskOrigin.RUN,
    )

    private fun show() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                MaterialTheme {
                    Box(
                        Modifier.size(WIDTH.dp, height.dp),
                    ) { ChatScreen(view, actions, actions::openModels) }
                }
            }
        }
    }

    /** The height [tag] is laid out in, and how much of it the screen shows; `null` when it is not there. */
    private fun size(tag: String): Pair<Float, Float>? =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.let {
            it.layoutInfo.height.toFloat() to
                it.boundsInRoot.height
        }

    private fun banners(): List<Int> =
        listOf(R.string.main_banner, R.string.chat_unattended).map {
            compose.onAllNodesWithText(context.getString(it)).fetchSemanticsNodes().size
        }

    private fun composerAndStopKeepTheirSize() {
        show()
        val wrong =
            SCALES.flatMap { fontScale ->
                HEIGHTS.mapNotNull { tall ->
                    scale = fontScale
                    height = tall
                    view = running(unattended = false)
                    compose.waitForIdle()
                    val mainOnly = listOf(size(ChatTags.INPUT), size(ChatTags.STOP))
                    view = running(unattended = true)
                    compose.waitForIdle()
                    val banners = listOf(size(ChatTags.INPUT), size(ChatTags.STOP))
                    // The stop button's touch target is taller than what it draws, so only the composer is whole.
                    val (input, stop) = mainOnly
                    val whole =
                        input != null && input.first > 0 && input.first == input.second && (stop?.second ?: 0f) > 0
                    "scale $fontScale height $tall: $mainOnly with both banners $banners".takeUnless {
                        whole && banners == mainOnly
                    }
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theComposerAndTheStopButtonKeepTheirSizeUnderBothBanners() = composerAndStopKeepTheirSize()

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h800dp")
    fun theComposerAndTheStopButtonKeepTheirSizeUnderBothBannersInChinese() = composerAndStopKeepTheirSize()

    /** Both banners can be read above the conversation, at a large font scale too. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun bothBannersAreShownAboveTheConversation() {
        scale = LARGE
        view = running(unattended = true)
        show()
        compose.waitForIdle()

        assertEquals(listOf(1, 1), banners())
        val top = { text: String ->
            compose
                .onAllNodesWithText(text)
                .fetchSemanticsNodes()
                .single()
                .boundsInRoot.top
        }
        val main = top(context.getString(R.string.main_banner))
        val mark = top(context.getString(R.string.chat_unattended))
        val first = top("check the weather")
        assertTrue("$main < $mark < $first", main < mark && mark < first)
    }

    /**
     * A long conversation under both banners still shows its latest entry: each entry before it is
     * taller than the screen, so a scroll that lands on any other item hides it.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theLatestEntryIsShownUnderBothBanners() {
        view = running(unattended = true, entries = LONG_CONVERSATION)
        show()
        compose.waitForIdle()

        val latest = compose.onAllNodesWithText("the latest answer").fetchSemanticsNodes().singleOrNull()
        val shown = latest?.boundsInRoot?.height ?: 0f
        assertTrue("the latest entry is on the screen: $shown", shown > 0f)
    }

    /**
     * The main display's banner is not part of the conversation: once a long conversation scrolled
     * to its latest entry, it is still on the screen, whole, while the unattended one scrolled away.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun theMainDisplaysBannerStaysOnTheScreenOnceTheConversationScrolledToItsEnd() {
        view = running(unattended = true, entries = LONG_CONVERSATION)
        show()
        compose.waitForIdle()

        val shown = { text: Int ->
            compose.onAllNodesWithText(context.getString(text)).fetchSemanticsNodes().singleOrNull()?.let {
                it.layoutInfo.height.toFloat() to it.boundsInRoot.height
            }
        }
        val main = shown(R.string.main_banner)
        assertTrue(
            "the main display's banner is whole on the screen: $main",
            main != null && main.first > 0 && main.first == main.second,
        )
        assertEquals("the unattended banner scrolled away", 0f, shown(R.string.chat_unattended)?.second ?: 0f)
    }
}

private const val WIDTH = 360
private const val TALLEST = 640
private const val LARGE = 1.3f

/** Enough of the sentence for an entry taller than the screen. */
private const val REPEATS = 16
private const val ENTRIES = 6

/** Entries each taller than the screen, then a short latest one. */
private val LONG_CONVERSATION: List<ChatEntry> =
    "check the weather in every city of the list and tell me which one is warmest ".repeat(REPEATS).let { long ->
        (1..ENTRIES).map { ChatEntry.UserText("$it $long") } + ChatEntry.AssistantText("the latest answer")
    }
private val SCALES = listOf(1f, LARGE, 2f)
private val HEIGHTS = listOf(TALLEST, 560, 480, 400, 340, 300, 260)
