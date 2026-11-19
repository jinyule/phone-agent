package dev.phoneagent.app.adb

import dev.phoneagent.core.adb.PairingFailure
import dev.phoneagent.core.adb.PairingResult

/**
 * How a pairing the user asked for ended ([BuiltinAdb.pair]), as the app's own type: the setup
 * may not name `core.adb`'s (design §10.3). Each one asks the user for something different
 * (design §8.1). Stored by its name only, with no code and no detail.
 */
internal enum class PairingOutcome {
    /** The device stored our key; a launch follows. */
    PAIRED,

    /** Nothing answered at the port: the pairing dialog is closed, or the port is stale. */
    UNREACHABLE,

    /** The device closed the connection before the key exchange ended: it refused this attempt. */
    REJECTED,

    /** The key exchange ended with different keys: the code was not the dialog's current one. */
    WRONG_CODE,

    /** No answer in time. */
    TIMEOUT,

    /** The TLS handshake or the keying material export failed. */
    TLS,

    /** The device broke the pairing wire format. */
    PROTOCOL,

    /** The new identity could not be stored (the system key store may be unavailable for now). */
    KEY_STORE_FAILED,
}

/** [result] as the app reports it. */
internal fun outcomeOf(result: PairingResult): PairingOutcome =
    when (result) {
        is PairingResult.Paired -> {
            PairingOutcome.PAIRED
        }

        is PairingResult.Failed -> {
            when (result.reason) {
                PairingFailure.UNREACHABLE -> PairingOutcome.UNREACHABLE
                PairingFailure.REJECTED -> PairingOutcome.REJECTED
                PairingFailure.WRONG_CODE -> PairingOutcome.WRONG_CODE
                PairingFailure.TIMEOUT -> PairingOutcome.TIMEOUT
                PairingFailure.TLS -> PairingOutcome.TLS
                PairingFailure.PROTOCOL -> PairingOutcome.PROTOCOL
            }
        }
    }
