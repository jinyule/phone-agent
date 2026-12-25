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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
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
 * with stop, the composer), fixed at the bottom. The height below the banner on one line is shared
 * out: each of the prompts and the controls keeps what it needs, up to an equal share of it, and
 * in turn the controls, then the prompts take what they need of what the others after them do not
 * keep. [prompts] is to scroll in the height it is given ([ChatPrompts]), so however little height
 * there is (the keyboard open, a large font) the stop button and the composer stay on the screen
 * and the prompts' buttons can be scrolled to. The banner shows whole where it fits in what is
 * left, else on one line ([MainBanner] `compact`), so it never takes more than that line from the
 * rest, and it is never gone. The conversation takes what is left, nothing when no height is left.
 * Without a banner the rest may take it all.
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
        val left = (total - line).coerceAtLeast(0)
        val below = subcompose(ChatSlot.CONTROLS, controls)
        val parts = below + subcompose(ChatSlot.PROMPTS, prompts)
        // What each keeps, from its intrinsic height; each then takes what it is measured to need.
        val share = left / parts.size.coerceAtLeast(1)
        val kept = parts.map { minOf(it.maxIntrinsicHeight(constraints.maxWidth), share) }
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
            (top + middle + answers + fixed).forEach { placeable ->
                placeable.place(0, y)
                y += placeable.height
            }
        }
    }
}

private enum class ChatSlot { WHOLE_SIZE, LINE_SIZE, BANNER, CONVERSATION, PROMPTS, CONTROLS }

/**
 * What [view] waits for and its problems, scrolled in the height the chat gives them, which screen
 * readers scroll too. Each new prompt or question shows from its top, so what it asks about shows
 * before its buttons do.
 */
@Composable
internal fun ChatPrompts(
    view: TaskView,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = remember(view.task, view.chat?.waitingFor?.id, view.question?.id) { ScrollState(0) }
    Column(Modifier.fillMaxWidth().verticalScroll(scroll), content = content)
}

/**
 * That the task runs on the main display, in front of the user, and why when it was not chosen.
 * [compact]: on one line, cut short where it does not fit there, with "Details" on one line beside
 * it; a tap on it opens the whole of it in a dialog, which scrolls where the window is too short for
 * it. The dialog stays open until the user closes it, also once the banner shows whole again (the
 * keyboard closed), and goes with the banner. Whether it is open is saved with the screen's state
 * under the banner's place, so the chat keys the banner by its task ([ChatScreen]).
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
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
