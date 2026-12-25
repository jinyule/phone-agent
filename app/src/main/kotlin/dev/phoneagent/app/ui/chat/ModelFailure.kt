package dev.phoneagent.app.ui.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.ui.settings.kindText
import dev.phoneagent.core.model.ModelErrorKind

/**
 * A turn the model request's failure ended: what failed and what the user can do; only when the
 * task [continues] does that include sending a message to continue ([failureHintText]).
 */
@Composable
internal fun ModelFailure(
    failure: ChatEntry.ModelFailed,
    continues: Boolean,
    onModels: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            stringResource(R.string.chat_model_failed),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.error,
        )
        Text(stringResource(kindText(failure.kind)), style = MaterialTheme.typography.bodyMedium)
        failureHintText(failure.kind, continues)?.let {
            Text(stringResource(it), style = MaterialTheme.typography.bodySmall)
        }
        if (failureOpensModels(failure.kind)) {
            TextButton(onClick = onModels) { Text(stringResource(R.string.chat_open_models)) }
        }
    }
}

/**
 * What the user can do after a model request failed with [kind], `null` for nothing to say. When
 * the task [continues] (the next command goes into it, `TaskView.takesCommands`), a failure that
 * waiting or the network may fix says to send a message to continue; otherwise (the computer opened
 * the task, or its agent display was lost: the composer's hint or the problem shown says that the
 * next message starts a new task) the hint leaves that out ([endedHint]).
 */
@StringRes
internal fun failureHintText(
    kind: ModelErrorKind,
    continues: Boolean,
): Int? = if (continues) failureHint(kind) else endedHint(failureHint(kind))

@StringRes
private fun failureHint(kind: ModelErrorKind): Int =
    when (kind) {
        ModelErrorKind.AUTH -> R.string.model_failed_hint_key
        ModelErrorKind.SIGN_IN_EXPIRED -> R.string.model_failed_hint_sign_in
        ModelErrorKind.PLAN_NOT_ELIGIBLE -> R.string.model_failed_hint_other_model
        ModelErrorKind.QUOTA_EXCEEDED -> R.string.model_failed_hint_quota
        ModelErrorKind.RATE_LIMITED -> R.string.model_failed_hint_later
        ModelErrorKind.OVERLOADED -> R.string.model_failed_hint_later
        ModelErrorKind.SERVER -> R.string.model_failed_hint_later
        ModelErrorKind.NETWORK -> R.string.model_failed_hint_network
        ModelErrorKind.CONTEXT_OVERFLOW -> R.string.model_failed_hint_too_long
        ModelErrorKind.INVALID_REQUEST -> R.string.model_failed_hint_request
        ModelErrorKind.REFUSAL -> R.string.model_failed_hint_refusal
        ModelErrorKind.PREFIX_BINDING_MISMATCH -> R.string.model_failed_hint_again
        ModelErrorKind.BAD_RESPONSE -> R.string.model_failed_hint_reply
    }

/**
 * [hint] without sending a message to continue, for a task the next message does not go into:
 * `null` for a hint that says nothing else.
 */
@StringRes
private fun endedHint(
    @StringRes hint: Int,
): Int? =
    when (hint) {
        R.string.model_failed_hint_sign_in -> R.string.model_failed_hint_sign_in_short
        R.string.model_failed_hint_quota -> R.string.model_failed_hint_quota_short
        R.string.model_failed_hint_network -> R.string.model_failed_hint_network_short
        R.string.model_failed_hint_reply -> R.string.model_failed_hint_reply_short
        R.string.model_failed_hint_later, R.string.model_failed_hint_again -> null
        else -> hint
    }

/**
 * Whether what [failureHintText] asks for after a failure of [kind] is done in the model settings:
 * the chat then offers the way there. A plan that may not be used points to another model. A task
 * keeps the model it was started with (the settings apply to new tasks only), so every hint that
 * leads to the settings ends with starting a new task, but for signing in again: the task goes on
 * with the same sign-in.
 */
internal fun failureOpensModels(kind: ModelErrorKind): Boolean =
    when (kind) {
        ModelErrorKind.AUTH,
        ModelErrorKind.SIGN_IN_EXPIRED,
        ModelErrorKind.PLAN_NOT_ELIGIBLE,
        ModelErrorKind.QUOTA_EXCEEDED,
        ModelErrorKind.NETWORK,
        ModelErrorKind.CONTEXT_OVERFLOW,
        ModelErrorKind.INVALID_REQUEST,
        ModelErrorKind.BAD_RESPONSE,
        -> true

        ModelErrorKind.RATE_LIMITED,
        ModelErrorKind.OVERLOADED,
        ModelErrorKind.SERVER,
        ModelErrorKind.REFUSAL,
        ModelErrorKind.PREFIX_BINDING_MISMATCH,
        -> false
    }
