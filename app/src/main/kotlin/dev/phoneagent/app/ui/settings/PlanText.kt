package dev.phoneagent.app.ui.settings

import androidx.annotation.StringRes
import dev.phoneagent.app.R
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignOutEnd

/** Whether nothing is left for the user to do. */
internal val SignInEnd.isGood: Boolean get() = this == SignInEnd.SIGNED_IN

/** Whether what the user asked for was done, with nothing left to do. */
internal val SignInEnded.isGood: Boolean
    get() =
        when (this) {
            is SignInEnded.SignedOut -> end == SignOutEnd.CONFIRMED
            is SignInEnded.Deleted -> removed.deleted && removed.signOut == SignOutEnd.CONFIRMED
            SignInEnded.SettingsKept -> false
        }

/** What an attempt to sign in came to, and what to do about it. */
@StringRes
@Suppress("CyclomaticComplexMethod") // One flat branch per end, kept exhaustive by the compiler.
internal fun signInEndText(end: SignInEnd): Int =
    when (end) {
        SignInEnd.SIGNED_IN -> R.string.plan_end_signed_in
        SignInEnd.PLAN_DISABLED -> R.string.plan_access_off
        SignInEnd.BUSY -> R.string.plan_end_busy
        SignInEnd.DENIED -> R.string.plan_end_denied
        SignInEnd.TIMED_OUT -> R.string.plan_end_timed_out
        SignInEnd.NO_BROWSER -> R.string.plan_no_browser
        SignInEnd.NO_DEFAULT_BROWSER -> R.string.plan_no_default_browser
        SignInEnd.BROWSER_FAILED -> R.string.plan_browser_failed
        SignInEnd.PHONE -> R.string.plan_end_phone
        SignInEnd.NETWORK -> R.string.plan_end_network
        SignInEnd.FAILED -> R.string.plan_end_failed
        SignInEnd.OTHER_ACCOUNT -> R.string.plan_end_other_account
        SignInEnd.NOT_NOW -> R.string.plan_end_not_now
        SignInEnd.SAVE_FAILED -> R.string.plan_end_save_failed
    }

/** What a sign-in's [access] means to the user. */
@StringRes
internal fun accessText(access: PlanAccess): Int =
    when (access) {
        PlanAccess.READY -> R.string.plan_access_ready
        PlanAccess.PLAN_OFF -> R.string.plan_access_off
        PlanAccess.SIGN_IN_NEEDED -> R.string.plan_access_sign_in_needed
        PlanAccess.UNREADABLE -> R.string.plan_access_unreadable
    }

/** The label of signing in again with a sign-in of [access]; `null` where that cannot help. */
@StringRes
internal fun signInAgainText(access: PlanAccess): Int? =
    when (access) {
        PlanAccess.PLAN_OFF -> R.string.plan_allow
        PlanAccess.READY, PlanAccess.SIGN_IN_NEEDED -> R.string.plan_sign_in_again
        PlanAccess.UNREADABLE -> null
    }

/** Why a page did not open in the browser. */
@StringRes
internal fun notOpenedText(result: OpenResult): Int =
    when (result) {
        OpenResult.NO_BROWSER -> R.string.plan_no_browser
        OpenResult.NO_DEFAULT_BROWSER -> R.string.plan_no_default_browser
        OpenResult.OPENED, OpenResult.LAUNCH_FAILED -> R.string.plan_browser_failed
    }

/** What signing out or deleting came to. */
@StringRes
internal fun endedText(result: SignInEnded): Int =
    when (result) {
        is SignInEnded.SignedOut -> {
            signedOutText(result.end)
        }

        is SignInEnded.Deleted -> {
            if (result.removed.deleted) {
                deletedText(
                    result.removed.signOut,
                )
            } else {
                R.string.plan_not_deleted
            }
        }

        SignInEnded.SettingsKept -> {
            R.string.plan_settings_kept
        }
    }

@StringRes
private fun signedOutText(end: SignOutEnd): Int =
    when (end) {
        SignOutEnd.CONFIRMED -> R.string.plan_signed_out
        SignOutEnd.UNCONFIRMED -> R.string.plan_signed_out_unconfirmed
        SignOutEnd.NOT_SIGNED_OUT -> R.string.plan_not_signed_out
        SignOutEnd.INCOMPLETE -> R.string.plan_signed_out_incomplete
    }

/** A record that is gone: only whether ChatGPT confirmed the end is left to say. */
@StringRes
private fun deletedText(end: SignOutEnd): Int =
    if (end == SignOutEnd.CONFIRMED) R.string.plan_deleted else R.string.plan_deleted_unconfirmed
