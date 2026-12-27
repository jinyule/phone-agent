package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.systemEntryName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The entry of the system's list of paired devices that is this app's, and the user's to remove. */
internal fun pairedAs(): String = systemEntryName()

/** Where the last unpairing the user asked for in this process stands. */
internal enum class UnpairStage {
    /** Under way. */
    UNPAIRING,

    /** Over, with some of it not done, whatever failed: unpairing again does the rest. */
    FAILED,
}

/**
 * The user's unpairing ([SetupAction.UNPAIR]), in [scope], which must allow blocking: leaving the
 * page does not cut it off. It ends the pairing the user had asked for ([forgetPairing]: its search
 * and its last problem are over), then has the app unpair ([unpair], `false` when some of it did not
 * get done), also when the former failed. One at a time.
 */
internal class Unpairing(
    private val scope: CoroutineScope,
    private val forgetPairing: () -> Unit,
    private val unpair: suspend () -> Boolean,
) {
    private val current = MutableStateFlow<UnpairStage?>(null)

    /** Where the last one stands; `null` before any, once all of it was done, and once [paired] after it. */
    val state: StateFlow<UnpairStage?> = current.asStateFlow()

    /** The user unpairs; returns at once. Nothing more while one is under way. */
    fun start() {
        if (current.getAndUpdate { UnpairStage.UNPAIRING } == UnpairStage.UNPAIRING) return
        scope.launch {
            // Unless all of it is seen to be done; and nothing stays under way for good.
            var stage: UnpairStage? = UnpairStage.FAILED
            var pairingForgotten = false
            try {
                try {
                    forgetPairing()
                    pairingForgotten = true
                } finally {
                    if (unpair() && pairingForgotten) stage = null
                }
            } finally {
                current.value = stage
            }
        }
    }

    /** A pairing succeeded: what the last unpairing did not get done no longer matters. */
    fun paired() {
        current.update { if (it == UnpairStage.FAILED) null else it }
    }
}
