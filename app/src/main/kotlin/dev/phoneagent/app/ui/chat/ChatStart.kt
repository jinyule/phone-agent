package dev.phoneagent.app.ui.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.StartQuestion
import dev.phoneagent.app.task.StartTopic
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskView

/**
 * The chat's column: the main display's [banner] on top, the [conversation] under it, then the
 * [prompts] (what the task or its start waits for, problems), then the [controls] (the status row
 * with stop, the composer), fixed at the bottom. The first of [controls] is the status row, and its
 * least height (its minimum intrinsic height) that of its stop button. Where there is little height
 * (the keyboard open, a large font), the stop button comes first: it is whole wherever the chat is
 * as tall as it, and takes all the height there is where the chat is not.
 *
 * The height below the banner on one line is shared out: each of the prompts and the controls
 * keeps what it needs, up to an equal share of it, and in turn the controls, then the prompts take
 * what they need of what the others after them do not keep. Where the stop button needs more than
 * an equal share, the composer gives up what it keeps for it, down to nothing, then the prompts.
 * [prompts] is to scroll in the height it is given ([ChatPrompts]), so its buttons can be scrolled
 * to wherever it is given any. Where the prompts or the composer have no height they are not
 * placed: they are not shown and take no touch, but keep their state for when the height is back,
 * the composer its draft and its focus too, so what is typed meanwhile goes on into the draft.
 *
 * The banner shows whole where it fits in what is left, else on one line ([MainBanner] `compact`),
 * so it never takes more than that line from the rest, and it is always there where the chat has
 * height for the stop button and that line. Where it has not, the banner gives way to the stop
 * button: it is cut to the height left, and with none left it is not placed. The conversation
 * takes what is left, nothing when no height is left. Without a banner the rest may take it all.
 *
 * [prompts] and [controls] must be able to say their intrinsic heights, so nothing in them may be
 * composed as it is measured (a lazy list, `BoxWithConstraints`).
 */
@Composable
internal fun ChatColumn(
    banner: (@Composable (compact: Boolean) -> Unit)?,
    conversation: @Composable () -> Unit,
    prompts: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    controls: @Composable () -> Unit,
) {
    SubcomposeLayout(modifier) { constraints ->
        val loose = constraints.copy(minHeight = 0)
        val total = constraints.maxHeight
        // How tall the banner is whole and on one line, measured on copies the user never sees nor hears.
        val heightOf = { slot: ChatSlot, compact: Boolean ->
            banner?.let { content ->
                subcompose(slot) { Box(Modifier.clearAndSetSemantics {}) { content(compact) } }
                    .maxOfOrNull { it.measure(loose.copy(maxHeight = Constraints.Infinity)).height }
            } ?: 0
        }
        val whole = heightOf(ChatSlot.WHOLE_SIZE, false)
        val line = heightOf(ChatSlot.LINE_SIZE, true)
        val below = subcompose(ChatSlot.CONTROLS, controls)
        val parts = below + subcompose(ChatSlot.PROMPTS, prompts)
        // The stop button's height, which the banner gives way to.
        val stop = minOf(below.firstOrNull()?.minIntrinsicHeight(constraints.maxWidth) ?: 0, total)
        val left = (total - line).coerceAtLeast(stop)
        // What each keeps, from its intrinsic height; each then takes what it is measured to need.
        val kept = keptOf(left, stop, parts.map { it.maxIntrinsicHeight(constraints.maxWidth) })
        var used = 0
        val placed =
            parts.mapIndexed { index, part ->
                val most = (left - used - kept.drop(index + 1).sum()).coerceAtLeast(0)
                part.measure(loose.copy(maxHeight = most)).also { used += it.height }
            }
        val fixed = placed.take(below.size)
        val answers = placed.drop(below.size)
        val room = (total - placed.sumOf { it.height }).coerceAtLeast(0)
        val compact = whole > room
        val top =
            banner
                ?.let { content ->
                    subcompose(ChatSlot.BANNER) { content(compact) }.map { it.measure(loose.copy(maxHeight = room)) }
                }.orEmpty()
        val bannerHeight = top.sumOf { it.height }
        val rest = (room - bannerHeight).coerceAtLeast(0)
        val middle =
            subcompose(ChatSlot.CONVERSATION, conversation)
                .map { it.measure(Constraints.fixed(constraints.maxWidth, rest)) }
        layout(constraints.maxWidth, total) {
            var y = 0
            // With no height the banner, the prompts and the composer are not placed: a touch near could reach them.
            val above = top.filter { it.height > 0 } + middle + answers.filter { it.height > 0 }
            val bottom = fixed.take(1) + fixed.drop(1).filter { it.height > 0 }
            (above + bottom).forEach { placeable ->
                placeable.place(0, y)
                y += placeable.height
            }
        }
    }
}

/**
 * What each of the chat's parts keeps of [left] for itself: what it [needs], up to an equal share;
 * the first at least [stop], which is no more than [left]. Where that is more than the shares leave
 * it, the parts after it give up what they keep in turn, the second first.
 */
private fun keptOf(
    left: Int,
    stop: Int,
    needs: List<Int>,
): List<Int> {
    val share = left / needs.size.coerceAtLeast(1)
    val first = maxOf(minOf(needs.firstOrNull() ?: 0, share), stop)
    var over = first + needs.drop(1).sumOf { minOf(it, share) } - left
    val rest =
        needs.drop(1).map { need ->
            val own = minOf(need, share)
            val given = over.coerceIn(0, own)
            over -= given
            own - given
        }
    return listOf(first) + rest
}

private enum class ChatSlot { WHOLE_SIZE, LINE_SIZE, BANNER, CONVERSATION, PROMPTS, CONTROLS }

/**
 * What [view] waits for and its problems, scrolled in the height the chat gives them, which screen
 * readers scroll too. Each new prompt or question shows from its top, so what it asks about shows
 * before its buttons do; so do the ones there once the chat has height for them again after it had
 * none, and a confirmation is armed anew then ([LocalPromptsShown]). Only a touch inside that height
 * answers: one beside it is no tap on a button scrolled near its edge, however low it is
 * ([dropTapsBegunOutside]). A button must itself show in that area ([PromptAction]).
 * While there is more below, a line with an arrow marks it along the
 * bottom edge ([marksMoreBelow]).
 */
@Composable
internal fun ChatPrompts(
    view: TaskView,
    content: @Composable ColumnScope.() -> Unit,
) {
    var shown by remember { mutableStateOf(false) }
    val scroll = remember(view.task, view.chat?.waitingFor?.id, view.question?.id, shown) { ScrollState(0) }
    val viewport = remember(scroll) { PromptViewport(scroll) }
    CompositionLocalProvider(LocalPromptsShown provides shown, LocalPromptViewport provides viewport) {
        Column(
            Modifier
                .fillMaxWidth()
                .onSizeChanged { shown = it.height > 0 }
                .onPlaced { viewport.area = it }
                .dropTapsBegunOutside()
                .marksMoreBelow(scroll, MaterialTheme.colorScheme.onSurfaceVariant)
                .verticalScroll(scroll),
            content = content,
        )
    }
}

/**
 * While [scroll] can go on down, draws a line in [color] along the bottom edge and an arrow down
 * above its end: a card cut between two lines looks whole, its buttons missing. Drawn only, so there
 * is nothing to touch or to read out; screen readers have the scroll semantics. On a card the arrow
 * keeps to the space at its end, clear of its text and its buttons; text as wide as the area (a
 * problem) it may cross.
 */
private fun Modifier.marksMoreBelow(
    scroll: ScrollState,
    color: Color,
): Modifier =
    drawWithContent {
        drawContent()
        if (scroll.canScrollForward) {
            clipRect {
                val stroke = MORE_BELOW_STROKE.toPx()
                val half = 4.dp.toPx()
                val fromEnd = 6.dp.toPx()
                drawRect(color, Offset(0f, size.height - stroke), Size(size.width, stroke))
                val x = if (layoutDirection == LayoutDirection.Ltr) size.width - fromEnd else fromEnd
                val tip = Offset(x, size.height - 3 * stroke)
                drawLine(color, tip - Offset(half, half), tip, stroke, StrokeCap.Round)
                drawLine(color, tip - Offset(-half, half), tip, stroke, StrokeCap.Round)
            }
        }
    }

/** Whether the chat has any height for its prompts; `false` until they are first laid out. */
internal val LocalPromptsShown: ProvidableCompositionLocal<Boolean> = compositionLocalOf { true }

/**
 * That the task runs on the main display, in front of the user, and why when it was not chosen.
 * [compact]: on one line, cut short where it does not fit there, with "Details" on one line beside
 * it; in less height than that takes, the space around the line goes first, and nothing of it is
 * drawn or touched past that height. A tap on it opens the whole of it in a dialog, which scrolls
 * where the window is too short for it. The dialog stays open until the user closes it, also once
 * the banner shows whole again (the keyboard closed), and goes with the banner. Whether it is open
 * is saved with the screen's state under the banner's place, so the chat keys the banner by its
 * task ([ChatScreen]).
 */
@Composable
internal fun MainBanner(
    main: SurfacePlan.Main,
    compact: Boolean = false,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (compact) {
        Card(
            onClick = { open = true },
            // The card takes the least height of what is touched, also past the height it is given: clipped to it.
            modifier = Modifier.fillMaxWidth().clipToBounds().paddingThatGivesWay(4.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp).paddingThatGivesWay(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.main_banner),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    stringResource(R.string.main_banner_more),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    } else {
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MainBannerText(main)
            }
        }
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) { MainBannerText(main) }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text(stringResource(R.string.main_banner_close)) }
            },
        )
    }
}

/** The main display's banner in full: that the task runs there, and why when it was not chosen. */
@Composable
private fun MainBannerText(main: SurfacePlan.Main) {
    Text(stringResource(R.string.main_banner), style = MaterialTheme.typography.bodyMedium)
    main.reason?.let { Text(stringResource(mainReasonText(it)), style = MaterialTheme.typography.bodySmall) }
}

/**
 * That the task runs unattended (`TaskView.unattended`): steps that need the user's confirmation
 * are refused at once, and it asks no questions and hands nothing over.
 */
@Composable
internal fun UnattendedBanner() {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Text(
            stringResource(R.string.chat_unattended),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(12.dp),
        )
    }
}

/** The question asked before the task starts, with a button for each answer it offers. */
@Composable
internal fun StartPrompt(
    question: StartQuestion,
    actions: ChatActions,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (question.ask.topic) {
                StartTopic.MAIN_DISPLAY -> {
                    Text(stringResource(R.string.start_main_title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.start_main_body), style = MaterialTheme.typography.bodyLarge)
                }
            }
            question.ask.reason?.let {
                Text(
                    stringResource(mainReasonText(it)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                question.ask.options.forEach { option ->
                    val answer = { actions.answerStart(question.id, option) }
                    PromptAction {
                        if (option == StartOption.CONTINUE) {
                            Button(onClick = answer) { Text(stringResource(startOptionText(option))) }
                        } else {
                            OutlinedButton(onClick = answer) { Text(stringResource(startOptionText(option))) }
                        }
                    }
                }
            }
        }
    }
}
