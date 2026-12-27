package dev.phoneagent.app.adb

import dev.phoneagent.core.adb.CommandFailure
import dev.phoneagent.core.adb.ConnectFailure

/**
 * How an automatic helper launch ended, as the setup screens may know it: app types only, so the
 * setup package never names `core.adb` (APP_CLASS_BOUNDARIES). The names are what "copy
 * diagnostics" shows; they hold no port, nonce or command output.
 */
internal enum class LaunchKind {
    /** [LaunchOutcome.Launched]. */
    LAUNCHED,

    /** [LaunchOutcome.AlreadyConnected]. */
    ALREADY_CONNECTED,

    /** [LaunchOutcome.NotPaired] for [NotPairedReason.NEVER_PAIRED]. */
    NEVER_PAIRED,

    /** [LaunchOutcome.NotPaired] for [NotPairedReason.IDENTITY_REPLACED]. */
    IDENTITY_REPLACED,

    /** [LaunchOutcome.NotPaired] for [NotPairedReason.USER_UNPAIRED]. */
    USER_UNPAIRED,

    /** [LaunchOutcome.WirelessDebuggingOff]. */
    WIRELESS_DEBUGGING_OFF,

    /** [LaunchOutcome.IdentityUnusable]: pairing again replaces the identity. */
    IDENTITY_UNUSABLE,

    /** [LaunchOutcome.Unauthorized]. */
    UNAUTHORIZED,

    /** [LaunchOutcome.NoConnection]: no candidate, or nothing answered (off, stale port, timeout). */
    NO_CONNECTION,

    /** [LaunchOutcome.NoConnection] on a TLS or protocol failure. */
    CONNECTION_ERROR,

    /** [LaunchOutcome.NoNonce]. */
    NO_NONCE,

    /** [LaunchOutcome.CommandFailed] with [CommandFailure.TOO_LONG]: our command is too long, our bug. */
    COMMAND_TOO_LONG,

    /** [LaunchOutcome.CommandFailed] with [CommandFailure.REFUSED]. */
    COMMAND_REFUSED,

    /** [LaunchOutcome.CommandFailed] that did not run to the end for another reason. */
    COMMAND_UNFINISHED,

    /** [LaunchOutcome.CommandFailed] that ran to the end with a status other than 0. */
    COMMAND_EXIT_STATUS,

    /** [LaunchOutcome.NoHandoff]. */
    NO_HANDOFF,

    /** [LaunchOutcome.TooManyEarlyExits]. */
    TOO_MANY_EARLY_EXITS,

    /** The identity could not be read (an IOException from the key store); no launch was tried. */
    IDENTITY_UNREADABLE,

    /**
     * The launch failed with neither an outcome nor cancellation: a bug, or a failure of the
     * system below the launcher (NsdManager, a TLS provider). Only its class is logged.
     */
    UNEXPECTED_FAILURE,
}

/**
 * The last automatic launch: its [kind], when it ended ([atMs], on the launcher's clock,
 * `elapsedRealtime`), [repeats], how many launches in a row ended as [kind], this one included,
 * and [earlyExits], the consecutive early exits counted then.
 */
internal data class LaunchReport(
    val kind: LaunchKind,
    val atMs: Long,
    val repeats: Int,
    val earlyExits: Int,
)

/** The kind of this outcome. */
internal fun LaunchOutcome.kind(): LaunchKind =
    when (this) {
        is LaunchOutcome.Launched -> LaunchKind.LAUNCHED
        LaunchOutcome.AlreadyConnected -> LaunchKind.ALREADY_CONNECTED
        is LaunchOutcome.NotPaired -> notPairedKind(reason)
        LaunchOutcome.WirelessDebuggingOff -> LaunchKind.WIRELESS_DEBUGGING_OFF
        LaunchOutcome.IdentityUnusable -> LaunchKind.IDENTITY_UNUSABLE
        LaunchOutcome.Unauthorized -> LaunchKind.UNAUTHORIZED
        is LaunchOutcome.NoConnection -> connectionKind(search.lastFailure?.reason)
        is LaunchOutcome.NoNonce -> LaunchKind.NO_NONCE
        is LaunchOutcome.CommandFailed -> commandKind(failure)
        is LaunchOutcome.NoHandoff -> LaunchKind.NO_HANDOFF
        is LaunchOutcome.TooManyEarlyExits -> LaunchKind.TOO_MANY_EARLY_EXITS
    }

/**
 * This outcome for the log: its kind and its numbers, nothing more. Its text (a failure's detail,
 * a reason) may hold an address, a port or a peer's name.
 */
internal fun LaunchOutcome.logged(): String =
    when (this) {
        is LaunchOutcome.Launched -> "${kind()} pid=$pid"

        is LaunchOutcome.CommandFailed -> "${kind()} exit=$exitCode output_chars=$outputChars"

        is LaunchOutcome.NoHandoff -> "${kind()} waited_ms=$waitedMs"

        is LaunchOutcome.TooManyEarlyExits -> "${kind()} exits=$exits"

        LaunchOutcome.AlreadyConnected,
        is LaunchOutcome.NotPaired,
        LaunchOutcome.WirelessDebuggingOff,
        LaunchOutcome.IdentityUnusable,
        LaunchOutcome.Unauthorized,
        is LaunchOutcome.NoConnection,
        is LaunchOutcome.NoNonce,
        -> kind().name
    }

private fun notPairedKind(reason: NotPairedReason): LaunchKind =
    when (reason) {
        NotPairedReason.NEVER_PAIRED -> LaunchKind.NEVER_PAIRED
        NotPairedReason.IDENTITY_REPLACED -> LaunchKind.IDENTITY_REPLACED
        NotPairedReason.USER_UNPAIRED -> LaunchKind.USER_UNPAIRED
    }

/** [failure] is `null` when no source gave a candidate. */
private fun connectionKind(failure: ConnectFailure?): LaunchKind =
    when (failure) {
        null, ConnectFailure.UNREACHABLE, ConnectFailure.TIMEOUT -> LaunchKind.NO_CONNECTION

        ConnectFailure.TLS, ConnectFailure.PROTOCOL -> LaunchKind.CONNECTION_ERROR

        // The launcher reports a refusal as Unauthorized before it gets here.
        ConnectFailure.UNAUTHORIZED -> LaunchKind.UNAUTHORIZED
    }

/** [failure] is `null` when the command ran to the end (with a status other than 0). */
private fun commandKind(failure: CommandFailure?): LaunchKind =
    when (failure) {
        null -> LaunchKind.COMMAND_EXIT_STATUS

        CommandFailure.TOO_LONG -> LaunchKind.COMMAND_TOO_LONG

        CommandFailure.REFUSED -> LaunchKind.COMMAND_REFUSED

        CommandFailure.CLOSED,
        CommandFailure.PROTOCOL,
        CommandFailure.OUTPUT_TOO_LARGE,
        CommandFailure.TIMEOUT,
        -> LaunchKind.COMMAND_UNFINISHED
    }
