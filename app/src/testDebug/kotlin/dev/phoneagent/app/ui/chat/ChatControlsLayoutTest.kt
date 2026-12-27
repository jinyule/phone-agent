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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.StartAsk
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.StartQuestion
import dev.phoneagent.app.task.StartTopic
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Question
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.QuestionAsked
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The chat's controls on a 360dp-wide phone, with real text layout, under a prompt as tall as they
 * come: a confirmation with all its lines, a question, a step by hand, a question before the start
 * and problems, with and without the main display's banner, and unattended. Whatever the height
 * left (the keyboard open) and the font scale, the stop button is as tall as without a prompt and
 * takes a touch without scrolling, below all of the prompts' area; the prompt shows from its top,
 * and each of its buttons ("Allow" and "Don't allow" among them) takes a touch once scrolled to, as
 * a screen reader scrolls; the main display's banner still shows. The composer stays whole on the
 * screen and those buttons show their touch target, but on the lowest screens, where they give way
 * to the stop button.
 * Robolectric's fonts are not the device's, so nothing is compared with numbers of its own.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatControlsLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private var view by mutableStateOf(TaskView())
    private var height by mutableIntStateOf(TALLEST)
    private var scale by mutableFloatStateOf(1f)

    private fun show() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                MaterialTheme {
                    Box(Modifier.size(WIDTH.dp, height.dp)) { ChatScreen(view, actions, actions::openModels) }
                }
            }
        }
    }

    /** Each of [scenarios] at each font scale and height; what is wrong in each where anything is. */
    private fun everyControlCanBeReached(vararg scenarios: Scenario) {
        show()
        val wrong =
            scenarios.flatMap { scenario -> each(scenario) }

        assertEquals(emptyList<String>(), wrong)
    }

    private fun each(scenario: Scenario): List<String> =
        SCALES.flatMap { fontScale ->
            scale = fontScale
            height = TALLEST
            view = scenario.bare
            compose.waitForIdle()
            val stop = compose.heightOf(ChatTags.STOP)
            HEIGHTS.mapNotNull { tall ->
                height = tall
                // Without the prompt first, so the prompt is built anew and shows from its top.
                view = scenario.bare
                compose.waitForIdle()
                val bare = compose.heightOf(ChatTags.INPUT)
                view = scenario.view
                compose.waitForIdle()
                // Past a card's arming, so its buttons take a touch.
                compose.mainClock.advanceTimeBy(CARD_ARMING_MS + ARMING_MARGIN_MS)
                compose.waitForIdle()
                val bottom = tall * context.resources.displayMetrics.density
                val input = compose.heightOf(ChatTags.INPUT)
                val roomy =
                    listOf("composer $input, $bare without the prompt").takeUnless { tall < TALLEST || input == bare }
                val stopped = compose.stopNotTaken(actions, stop)
                val problems = compose.unreachable(context, scenario, bottom, actions) + roomy.orEmpty() + stopped
                "${scenario.name} at scale $fontScale height $tall: $problems".takeUnless { problems.isEmpty() }
            }
        }

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun aConfirmationCanBeAnsweredAndStopped() = everyControlCanBeReached(CONFIRMATION)

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun aConfirmationOnTheMainDisplayCanBeAnsweredAndStopped() = everyControlCanBeReached(CONFIRMATION_ON_MAIN)

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h800dp")
    fun aConfirmationOnTheMainDisplayCanBeAnsweredAndStoppedInChinese() = everyControlCanBeReached(CONFIRMATION_ON_MAIN)

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun aStartQuestionAConfirmationAndProblemsCanBeAnsweredAndStopped() = everyControlCanBeReached(EVERYTHING)

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h800dp")
    fun aStartQuestionAConfirmationAndProblemsCanBeAnsweredAndStoppedInChinese() = everyControlCanBeReached(EVERYTHING)

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun aQuestionAndAStepByHandCanBeAnsweredAndStopped() = everyControlCanBeReached(QUESTION_ON_MAIN, HANDOFF_ON_MAIN)

    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun anUnattendedTasksStartQuestionCanBeAnsweredAndStopped() = everyControlCanBeReached(UNATTENDED)

    /**
     * On a short screen at the largest font scale, a confirmation scrolled to its buttons is
     * approved by a tap there; the next prompt of the task shows from its top again, its question
     * before its buttons. So does a question before the start taking the place of one scrolled to
     * its buttons.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun aPromptScrolledToIsAnsweredAndTheNextShowsFromItsTop() {
        scale = LARGEST
        height = ROOMY
        view = CONFIRMATION_ON_MAIN.view
        show()
        compose.waitForIdle()
        val approve = hasText(context.getString(R.string.confirm_approve)) and hasClickAction()
        val scrolls = compose.onAllNodes(approve and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes()
        assertEquals("approvals that scroll into view", 1, scrolls.size)
        compose.onAllNodes(approve).onFirst().performScrollTo()
        compose.mainClock.advanceTimeBy(CARD_ARMING_MS + ARMING_MARGIN_MS)
        compose.onAllNodes(approve).onFirst().performClick()
        compose.waitForIdle()
        val title = { compose.shown(hasText(context.getString(R.string.confirm_title))) }
        val scrolled = title()

        view = CONFIRMATION_ON_MAIN.view.confirming(NEXT_PROMPT)
        compose.waitForIdle()
        val next = title()

        val startTitle = { compose.shown(hasText(context.getString(R.string.start_main_title))) }
        view = ASKED_TO_START
        compose.waitForIdle()
        val cancel = hasText(context.getString(R.string.start_cancel)) and hasClickAction()
        compose.onAllNodes(cancel).onFirst().performScrollTo()
        compose.waitForIdle()
        val startScrolled = startTitle()
        view = ASKED_TO_START.copy(question = START.copy(id = 2L))
        compose.waitForIdle()

        assertEquals(listOf(PROMPT to UserReply.Approve), actions.answers)
        assertEquals(
            "a title once scrolled to the buttons, and the next one's; of a confirmation, then before a start",
            listOf(false, true, false, true),
            listOf(scrolled > 0f, next > 0f, startScrolled > 0f, startTitle() > 0f),
        )
    }
}

/**
 * A view whose controls are checked: [top] is the text the prompt area starts with, [buttons]
 * the texts of the buttons that answer and what a tap on each does ([taken]), [main] whether the
 * main display's banner is there.
 */
private class Scenario(
    val name: String,
    val view: TaskView,
    val top: Int,
    val buttons: Context.() -> Map<String, Any>,
    val main: Boolean = view.mainDisplay != null,
) {
    /** The same task running, with nothing to answer and no problem. */
    val bare: TaskView
        get() =
            view.copy(
                chat =
                    ChatState(
                        entries = view.chat?.entries.orEmpty(),
                        phase = Phase.Running(1, 1),
                        unattended = view.chat?.unattended == true,
                    ),
                question = null,
                problem = null,
                displayLost = false,
            )
}

/** The height [tag] is laid out in; 0 when it is not there. */
private fun ComposeContentTestRule.heightOf(tag: String): Int =
    onAllNodes(hasTestTag(tag))
        .fetchSemanticsNodes()
        .singleOrNull()
        ?.size
        ?.height ?: 0

/** What the actions took since this was last asked: answers, answers before a start, the way to the models, stops. */
private fun RecordingChatActions.taken(): List<Any> {
    val all =
        buildList<Any> {
            addAll(answers)
            addAll(startAnswers)
            repeat(models) { add(MODELS) }
            repeat(stops) { add(ChatTags.STOP) }
        }
    answers.clear()
    startAnswers.clear()
    models = 0
    stops = 0
    return all
}

/** Why the stop button, [tall] px without a prompt, does not take a touch, no more nor less; empty when it does. */
private fun ComposeContentTestRule.stopNotTaken(
    actions: RecordingChatActions,
    tall: Int,
): List<String> {
    actions.taken()
    onAllNodes(hasTestTag(ChatTags.STOP)).onFirst().performTouchInput { click() }
    waitForIdle()
    val taken = actions.taken()
    val height = heightOf(ChatTags.STOP)
    return listOf("the stop button $height tall of $tall, a touch on it does $taken")
        .takeUnless { height == tall && taken == listOf(ChatTags.STOP) }
        .orEmpty()
}

/** What keeps [scenario] from being used, with [bottom] the screen's bottom in px. */
private fun ComposeContentTestRule.unreachable(
    context: Context,
    scenario: Scenario,
    bottom: Float,
    actions: RecordingChatActions,
): List<String> {
    val density = context.resources.displayMetrics.density
    val roomy = bottom >= ROOMY * density
    val composer = listOf(ChatTags.INPUT, ChatTags.SEND).takeIf { roomy }.orEmpty()
    val fixed =
        (listOf(ChatTags.STOP) + composer).mapNotNull { tag ->
            val node = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().singleOrNull()
            "$tag ${node?.boundsInRoot} of ${node?.size}".takeUnless {
                node != null && node.onScreen(bottom) && hasClickAction().matches(node)
            }
        }
    val top = onChat(hasText(context.getString(scenario.top)))?.boundsInRoot
    val stop = onAllNodes(hasTestTag(ChatTags.STOP)).fetchSemanticsNodes().singleOrNull()?.boundsInRoot
    val first =
        listOf("the prompt's top $top not on the screen above the stop button $stop")
            .takeUnless {
                top != null && top.height > 0f && stop != null && top.bottom <= stop.top
            }.orEmpty()
    val area = onChat(hasScrollAction() and hasAnyDescendant(hasText(context.getString(scenario.top))))?.boundsInRoot
    val status = onChat(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))?.boundsInRoot
    val over =
        listOf("the prompts' area $area over the status $status or the stop button $stop")
            .takeUnless {
                area != null && status != null && stop != null && area.bottom <= minOf(status.top, stop.top)
            }.orEmpty()
    val banner = onChat(hasText(context.getString(R.string.main_banner)))
    val main =
        listOf("main display's banner ${banner?.boundsInRoot}")
            .takeUnless {
                !scenario.main || banner?.onScreen(bottom) == true
            }.orEmpty()
    val target = if (roomy) TOUCH_TARGET * density else 1f
    val buttons =
        scenario.buttons(context).mapNotNull { (label, answer) ->
            reach(label, bottom, target) ?: notTaken(label, answer, actions)
        }
    return fixed + first + over + main + buttons
}

/**
 * Why the button [label] cannot be tapped once scrolled to, `null` when it can: once scrolled to,
 * all of it is on the screen, or [target] of its height where it is taller than what shows it.
 */
private fun ComposeContentTestRule.reach(
    label: String,
    bottom: Float,
    target: Float,
): String? {
    val button = hasText(label) and hasClickAction()
    val node = onAllNodes(button).fetchSemanticsNodes().singleOrNull()
    return when {
        node == null -> {
            "$label: not there"
        }

        node.onScreen(bottom) -> {
            null
        }

        onAllNodes(button and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isEmpty() -> {
            "$label: ${node.boundsInRoot} of ${node.size}, nothing scrolls it"
        }

        else -> {
            onAllNodes(button).onFirst().performScrollTo()
            waitForIdle()
            val scrolled = onAllNodes(button).fetchSemanticsNodes().single()
            val shown = scrolled.boundsInRoot
            val enough = shown.height >= minOf(target, scrolled.size.height.toFloat())
            "$label: $shown of ${scrolled.size} once scrolled to".takeUnless {
                scrolled.onScreen(bottom) || (shown.top >= 0f && shown.bottom <= bottom && enough)
            }
        }
    }
}

/** What a touch on the button [label], where it shows, does other than [answer]; `null` when it is that alone. */
private fun ComposeContentTestRule.notTaken(
    label: String,
    answer: Any,
    actions: RecordingChatActions,
): String? {
    actions.taken()
    onAllNodes(hasText(label) and hasClickAction()).onFirst().performTouchInput { click() }
    waitForIdle()
    val taken = actions.taken()
    return "$label: a touch on it does $taken, not $answer".takeUnless { taken == listOf(answer) }
}

/** Whether the screen shows all of the node, above [bottom]. */
private fun SemanticsNode.onScreen(bottom: Float): Boolean =
    size.height > 0 && size.height.toFloat() == boundsInRoot.height && boundsInRoot.top >= 0f &&
        boundsInRoot.bottom <= bottom

/** The node of [matcher] on the chat, not in a dialog; `null` when there is none. */
private fun ComposeContentTestRule.onChat(matcher: SemanticsMatcher): SemanticsNode? =
    onAllNodes(matcher and !hasAnyAncestor(isDialog()), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .singleOrNull { it.layoutInfo.isPlaced }

/** How much of the node of [matcher] on the chat the screen shows, 0 when it is not there. */
private fun ComposeContentTestRule.shown(matcher: SemanticsMatcher): Float = onChat(matcher)?.boundsInRoot?.height ?: 0f

private val TASK = TaskId("task-a")
private val PROMPT = PromptId("prompt-1")
private val NEXT_PROMPT = PromptId("prompt-2")

private val MAIN = SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)

private val START =
    StartQuestion(
        1L,
        StartAsk(
            StartTopic.MAIN_DISPLAY,
            listOf(StartOption.CONTINUE, StartOption.CANCEL),
            SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
        ),
    )

/** A task on the main display that asks [START] before it starts. */
private val ASKED_TO_START =
    TaskView(chat = ChatState(phase = Phase.Running(1, 1)), question = START, mainDisplay = MAIN, task = TASK)

/** What the button to the model settings does, among what the actions took. */
private const val MODELS = "models"

private val CONFIRM_BUTTONS: Context.() -> Map<String, Any> = {
    mapOf(
        getString(R.string.confirm_approve) to (PROMPT to UserReply.Approve),
        getString(R.string.confirm_reject) to (PROMPT to UserReply.Reject),
    )
}

private val START_BUTTONS: Context.() -> Map<String, Any> = {
    mapOf(
        getString(R.string.start_continue) to (START.id to StartOption.CONTINUE),
        getString(R.string.start_cancel) to (START.id to StartOption.CANCEL),
    )
}

private val CONFIRMATION =
    Scenario("confirmation", TaskView(task = TASK).confirming(PROMPT), R.string.confirm_title, CONFIRM_BUTTONS)

private val CONFIRMATION_ON_MAIN =
    Scenario(
        "confirmation on main",
        TaskView(task = TASK, mainDisplay = MAIN).confirming(PROMPT),
        R.string.confirm_title,
        CONFIRM_BUTTONS,
    )

private val EVERYTHING =
    Scenario(
        "everything",
        TaskView(
            task = TASK,
            mainDisplay = MAIN,
            question = START,
            problem = TaskProblem.NO_MODEL,
            displayLost = true,
        ).confirming(PROMPT),
        R.string.start_main_title,
        { START_BUTTONS() + CONFIRM_BUTTONS() + (getString(R.string.chat_open_models) to MODELS) },
    )

private val OPTIONS = listOf("Alpha", "Beta", "Gamma")

private val QUESTION_ON_MAIN =
    Scenario(
        "question on main",
        TaskView(
            chatOf(
                Phase.Waiting(WaitReason.USER, PROMPT),
                null,
                QuestionAsked(PROMPT, ToolCallId("call-2"), Question("Which one should I pick?", OPTIONS)),
            ),
            task = TASK,
            mainDisplay = MAIN,
        ),
        R.string.ask_title,
        {
            OPTIONS.associateWith { PROMPT to UserReply.Answer(it) } +
                (getString(R.string.ask_skip) to (PROMPT to UserReply.Decline))
        },
    )

private val HANDOFF_ON_MAIN =
    Scenario(
        "step by hand on main",
        TaskView(
            chatOf(
                Phase.Waiting(WaitReason.HANDOFF, PROMPT),
                null,
                HandoffStarted(PROMPT, HandoffKind.PAYMENT, "Pay the bill in the app, then come back"),
            ),
            task = TASK,
            mainDisplay = MAIN,
        ),
        R.string.handoff_kind_payment,
        {
            mapOf(
                getString(R.string.handoff_did_it) to (PROMPT to UserReply.HandoffDone),
                getString(R.string.handoff_give_back) to (PROMPT to UserReply.Decline),
            )
        },
    )

private val UNATTENDED =
    Scenario(
        "unattended",
        TaskView(
            chat =
                ChatState(
                    entries = listOf(ChatEntry.UserText("check the weather")),
                    phase = Phase.Running(1, 1),
                    unattended = true,
                ),
            question = START,
            problem = TaskProblem.NO_MODEL,
            mainDisplay = MAIN,
            origin = TaskOrigin.RUN,
        ),
        R.string.start_main_title,
        { START_BUTTONS() + (getString(R.string.chat_open_models) to MODELS) },
    )

private const val WIDTH = 360
private const val LARGEST = 2f

/** The tallest screen, in dp: it leaves the composer all it needs under any of the prompts. */
private const val TALLEST = 640

/** The height of a touch target, in dp. */
private const val TOUCH_TARGET = 48f

/** Past the end of the card's arming. */
private const val ARMING_MARGIN_MS = 50L

private val SCALES = listOf(1f, 1.3f, LARGEST)

/** From a tall screen down to what the keyboard leaves on a small one, or in landscape. */
private val HEIGHTS = listOf(TALLEST, 480, 400, 300, ROOMY, 220, 180, 140)

/** The lowest screen that has room for the composer and a touch target in the prompts' area at any font scale. */
private const val ROOMY = 260
