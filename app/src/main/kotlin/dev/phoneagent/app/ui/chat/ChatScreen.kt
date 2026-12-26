package dev.phoneagent.app.ui.chat

import android.view.Display
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.phoneagent.app.R
import dev.phoneagent.app.adapters.screen.GestureFlights
import dev.phoneagent.app.adapters.screen.processGestureFlights
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ConfirmCard
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/** How long a confirmation card's buttons stay disabled each time it shows (phase1 §6). */
internal const val CARD_ARMING_MS: Long = 400

/**
 * The chat with the app's task: the conversation and its steps, the prompt the task waits for
 * (confirmation, question, handoff), what kept the last command from running, and the composer.
 * While the task waits for a question the composer answers it. Stop shows while a run is opened,
 * runs or waits; "new task" once the task has no work. A question before a task starts shows
 * above the status. A task on the main display says so at the top, fixed above the conversation:
 * it warns the user off the phone while the task works it, down to one line that opens to the whole
 * of it when the height left (the keyboard open, a large font) has no room for more ([ChatColumn]).
 * One that runs unattended (what needs the user is refused at once there) says so at the top of the
 * conversation and scrolls with it. So however little height is left, the two banners take at most
 * that one line from the composer, and nothing from the stop button, which that line gives way to
 * where the chat has no height for both. The prompts, the question before a start and the problems
 * scroll in the height they are given above the status and the composer, which stay at
 * the bottom. The stop button is whole wherever the chat is as tall as it; the composer gives way
 * to it first, down to nothing, then the prompts, so in a window that low the composer, then the
 * buttons that answer, may need more height (the keyboard closed) to be reached ([ChatColumn]).
 * Commands given back ([TaskView.unsent]: the run before still saved the task's log, or their start was cancelled) go
 * back into the composer once, oldest first, before what is typed there.
 * Once a command would not go into the task ([TaskView.takesCommands]), its stops say only why and
 * its model failures do not say to send a message to continue, also while the next message is on
 * its way: for a task the computer opened the composer's hint says that a command starts a new
 * task; once the task's agent display is lost the problem of the loss says so, and stays shown above
 * another problem shown after it ([shownProblems]) until a new task starts, but for while the next
 * message is on its way.
 *
 * @param gestures the gestures in flight, which keep a confirmation card closed while one sent to the
 *   main display, where the chat is, may be under way.
 */
@Composable
internal fun ChatScreen(
    view: TaskView,
    actions: ChatActions,
    onModels: () -> Unit,
    modifier: Modifier = Modifier,
    gestures: GestureFlights = processGestureFlights,
) {
    val chat = view.chat
    val entries = chat?.entries.orEmpty()
    val continues = view.takesCommands
    val list = rememberLazyListState()
    // The unattended banner leads the conversation's items: the latest entry comes after it.
    val banners = if (view.unattended) 1 else 0
    LaunchedEffect(entries.size) { if (entries.isNotEmpty()) list.animateScrollToItem(banners + entries.lastIndex) }
    ChatColumn(
        // The banner is its task's: whether its dialog is open is saved under the task, so another
        // task's starts closed, also one shown once the process is made anew.
        banner = view.mainDisplay?.let { main -> { compact -> key(view.task) { MainBanner(main, compact) } } },
        conversation = {
            LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (view.unattended) item { UnattendedBanner() }
                if (entries.isEmpty()) {
                    item { Text(stringResource(R.string.chat_empty), modifier = Modifier.padding(vertical = 16.dp)) }
                }
                itemsIndexed(entries) { _, entry -> Entry(entry, continues, onModels) }
            }
        },
        prompts = {
            ChatPrompts(view) {
                view.question?.let { StartPrompt(it, actions) }
                chat?.waitingFor?.let { prompt ->
                    // Each task's prompt is a card of its own: one taking another's place is built anew, so
                    // a touch begun on the card before ends with it and answers neither.
                    key(view.task, prompt.id) { Prompt(view.task, prompt, view.mainDisplay != null, gestures, actions) }
                }
                shownProblems(view).forEach { Problem(it, onModels) }
            }
        },
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
    ) {
        Status(view, actions)
        Composer(view, actions)
    }
}

/**
 * [entry] of the conversation; a stop says that the next message continues the task when it
 * [continues]; a model failure offers [onModels] when the settings are where to act.
 */
@Composable
private fun Entry(
    entry: ChatEntry,
    continues: Boolean,
    onModels: () -> Unit,
) {
    when (entry) {
        is ChatEntry.UserText -> {
            Text(
                entry.text,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.fillMaxWidth().padding(start = 48.dp),
            )
        }

        is ChatEntry.AssistantText -> {
            Text(entry.text, style = MaterialTheme.typography.bodyLarge)
        }

        is ChatEntry.Step -> {
            StepCardView(entry)
        }

        is ChatEntry.ModelFailed -> {
            ModelFailure(entry, continues, onModels)
        }

        is ChatEntry.Stopped -> {
            Text(stringResource(stopText(entry.cause, continues)), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun StepCardView(step: ChatEntry.Step) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    toolText(step.tool)?.let { stringResource(it) } ?: step.tool,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(stringResource(stepStateText(step)), style = MaterialTheme.typography.labelMedium)
            }
            val card = step.card
            if (card != null) {
                Text(card.summary, style = MaterialTheme.typography.bodyMedium)
                shownDetails(card.details).forEach { detail ->
                    val label = detailText(detail.key)?.let { stringResource(it) } ?: detail.key
                    val value = detailValueText(detail)?.let { stringResource(it) } ?: detail.value
                    Text(stringResource(R.string.detail_line, label, value), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (step.showsWithheld) {
                Text(stringResource(R.string.step_withheld), style = MaterialTheme.typography.bodySmall)
            }
            step.place?.let { Text(stringResource(placeText(it)), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** The prompt [task] waits for, answered as [task]'s; [onMain]: the task runs on the main display. */
@Composable
private fun Prompt(
    task: TaskId?,
    prompt: PendingPrompt,
    onMain: Boolean,
    gestures: GestureFlights,
    actions: ChatActions,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (prompt) {
                is PendingPrompt.Confirm -> ConfirmPrompt(task, prompt, onMain, gestures, actions)
                is PendingPrompt.Ask -> AskPrompt(task, prompt, actions)
                is PendingPrompt.Handoff -> HandoffPrompt(task, prompt, onMain, actions)
            }
        }
    }
}

/**
 * A card to approve. For a task on the main display it says what an approval does there: the app
 * tries to move to the back, and a step that needs the screen checks what shows then
 * ([ChatViewModel.answer]). Its buttons are disabled for the first [CARD_ARMING_MS] each time it
 * shows (phase1 §6), so a tap meant for what was there before, and a touch that began then, is not
 * taken for an answer: when it first shows, a card of another task or prompt included, and each
 * time the screen comes back to the front (the activity resumes, also out from under something
 * translucent that only paused it); then they are closed from the moment it paused, a touch that
 * comes before the card is drawn again included. The time runs only while the chat has height for
 * its prompts ([LocalPromptsShown]), so it starts over once it has some again.
 * They are disabled as well while an accessibility gesture sent to the main display, where the
 * chat shows the card, may still be under way ([GestureFlights]), whichever display the task acts
 * on: it could land on the card. A touch that began while they were disabled is no tap, nor is one
 * while such a gesture is under way, the card not yet redrawn.
 */
@Composable
private fun ConfirmPrompt(
    task: TaskId?,
    prompt: PendingPrompt.Confirm,
    onMain: Boolean,
    gestures: GestureFlights,
    actions: ChatActions,
) {
    var armed by remember(task, prompt.id) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Closed as the page pauses, not when the cool-down's coroutine gets to end: a touch that comes
    // as the page is back, before a frame, must find it closed.
    DisposableEffect(task, prompt.id, lifecycle) {
        val pauses = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) armed = false }
        lifecycle.addObserver(pauses)
        onDispose { lifecycle.removeObserver(pauses) }
    }
    val shown = LocalPromptsShown.current
    LaunchedEffect(task, prompt.id, lifecycle, shown) {
        if (!shown) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                delay(CARD_ARMING_MS)
                armed = true
                awaitCancellation()
            } finally {
                armed = false
            }
        }
    }
    // The chat is on the main display: a gesture the system may still be making there could land on the card.
    val gestureOn by remember(gestures) { gestures.busy(Display.DEFAULT_DISPLAY) }
        .collectAsState(initial = gestures.isBusy(Display.DEFAULT_DISPLAY))
    val card = prompt.card
    Text(stringResource(R.string.confirm_title), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(reasonText(card.reason)), style = MaterialTheme.typography.labelLarge)
    Text(card.action, style = MaterialTheme.typography.bodyLarge)
    if (card.unverifiable) {
        Text(stringResource(R.string.confirm_unverifiable), style = MaterialTheme.typography.bodyMedium)
    }
    confirmLines(card).forEach { (label, value) ->
        Text(
            stringResource(R.string.detail_line, stringResource(label), value),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (onMain) Text(stringResource(R.string.confirm_main_returns), style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val open = armed && !gestureOn
        val isOpen by rememberUpdatedState(open)

        // Read as the touch goes down and as it is taken, not as last drawn.
        fun takesTouch() =
            isOpen && armed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                !gestures.isBusy(Display.DEFAULT_DISPLAY)
        val early = Modifier.dropTouchesBegunWhile { !takesTouch() }
        PromptAction {
            Button(
                onClick = { if (takesTouch()) actions.answer(task, prompt.id, UserReply.Approve) },
                modifier = early,
                enabled = open,
            ) { Text(stringResource(R.string.confirm_approve)) }
        }
        PromptAction {
            OutlinedButton(
                onClick = { if (takesTouch()) actions.answer(task, prompt.id, UserReply.Reject) },
                modifier = early,
                enabled = open,
            ) { Text(stringResource(R.string.confirm_reject)) }
        }
    }
}

/** The labelled lines of [card] it has: target, content, amount, app. */
@Composable
private fun confirmLines(card: ConfirmCard): List<Pair<Int, String>> {
    val amount =
        card.amount?.let { money ->
            val digits = amountDigits(money)
            money.currency?.let { stringResource(R.string.confirm_amount, it, digits) } ?: digits
        }
    return listOfNotNull(
        card.target?.let { R.string.detail_target to it },
        card.content?.let { R.string.detail_content to it },
        amount?.let { R.string.detail_amount to it },
        card.pkg?.let { R.string.detail_app to it },
    )
}

@Composable
private fun AskPrompt(
    task: TaskId?,
    prompt: PendingPrompt.Ask,
    actions: ChatActions,
) {
    Text(stringResource(R.string.ask_title), style = MaterialTheme.typography.titleSmall)
    Text(prompt.question.text, style = MaterialTheme.typography.bodyLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        prompt.question.options.forEach { option ->
            PromptAction {
                OutlinedButton(onClick = { actions.answer(task, prompt.id, UserReply.Answer(option)) }) { Text(option) }
            }
        }
    }
    Text(stringResource(R.string.ask_type_hint), style = MaterialTheme.typography.bodySmall)
    PromptAction {
        TextButton(
            onClick = { actions.answer(task, prompt.id, UserReply.Decline) },
        ) { Text(stringResource(R.string.ask_skip)) }
    }
}

/**
 * A step to do by hand. For a task on the main display it says what "done" does there: the answer
 * goes to the task, and the app tries to move to the back first ([ChatViewModel.answer]).
 */
@Composable
private fun HandoffPrompt(
    task: TaskId?,
    prompt: PendingPrompt.Handoff,
    onMain: Boolean,
    actions: ChatActions,
) {
    Text(stringResource(kindText(prompt.kind)), style = MaterialTheme.typography.titleSmall)
    Text(prompt.reason, style = MaterialTheme.typography.bodyLarge)
    if (onMain) {
        Text(
            stringResource(R.string.handoff_main_returns, stringResource(R.string.handoff_did_it)),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PromptAction {
            Button(
                onClick = { actions.answer(task, prompt.id, UserReply.HandoffDone) },
            ) { Text(stringResource(R.string.handoff_did_it)) }
        }
        PromptAction {
            OutlinedButton(onClick = {
                actions.answer(task, prompt.id, UserReply.Decline)
            }) { Text(stringResource(R.string.handoff_give_back)) }
        }
    }
}

@Composable
private fun Problem(
    problem: TaskProblem,
    onModels: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(stringResource(problemText(problem)), color = MaterialTheme.colorScheme.error)
        if (problem == TaskProblem.NO_MODEL || problem == TaskProblem.KEY_MISSING) {
            PromptAction {
                TextButton(onClick = onModels) { Text(stringResource(R.string.chat_open_models)) }
            }
        }
    }
}

/**
 * What the task is doing, read out when it changes (a retry may come and go while the screen
 * reader is elsewhere), with stop or new task. In a row lower than its text and its button need, the
 * space around them goes first, then the text is cut; the row's least height is the button's.
 */
@Composable
private fun Status(
    view: TaskView,
    actions: ChatActions,
) {
    val chat = view.chat
    Row(
        modifier = Modifier.fillMaxWidth().paddingThatGivesWay(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val said = statusLineText(view)
        Text(
            if (said == null) "" else stringResource(said),
            modifier = Modifier.weight(1f).asksNoLeastHeight().semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (view.stoppable) {
            OutlinedButton(onClick = actions::stop, modifier = Modifier.testTag(ChatTags.STOP)) {
                Text(stringResource(R.string.chat_stop))
            }
        } else if (chat != null && !view.busy) {
            TextButton(onClick = actions::newTask) { Text(stringResource(R.string.chat_new_task)) }
        }
    }
}

@Composable
private fun Composer(
    view: TaskView,
    actions: ChatActions,
) {
    var text by rememberSaveable { mutableStateOf("") }
    // Keyed by the count given back, not the commands: one given back as the composer takes an equal
    // list leaves the commands as they were, and the composer must take it too.
    LaunchedEffect(view.unsent.given) {
        val back = actions.takeUnsent()
        if (back.isNotEmpty()) text = (back + text).filter { it.isNotBlank() }.joinToString("\n")
    }
    val answering = view.chat?.waitingFor is PendingPrompt.Ask
    // A command never reaches a computer's task, an answer neither: it pauses the computer and
    // starts a task of the phone's. A task the computer started takes answers to its questions,
    // but a command stops it and starts a task of the phone's.
    val hint =
        when {
            view.origin == TaskOrigin.COMPUTER -> R.string.chat_computer_hint
            answering -> R.string.chat_answer_hint
            !view.origin.takesCommands -> R.string.chat_computer_hint
            else -> R.string.chat_input_hint
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .layout { measurable, constraints ->
                    // With only the bottom padding left, keep the draft and focus but take no touches.
                    val row = measurable.measure(constraints)
                    layout(row.width, row.height) {
                        if (row.height > 0) row.place(0, 0)
                    }
                },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text(stringResource(hint)) },
            modifier = Modifier.weight(1f).testTag(ChatTags.INPUT),
        )
        Button(
            onClick = {
                actions.send(text)
                text = ""
            },
            enabled = text.isNotBlank(),
            modifier = Modifier.testTag(ChatTags.SEND),
        ) { Text(stringResource(R.string.chat_send)) }
    }
}
