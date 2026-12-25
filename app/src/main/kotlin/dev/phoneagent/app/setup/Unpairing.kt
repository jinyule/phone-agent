package dev.phoneagent.app.setup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

/** Where the last unpairing the user asked for in this process stands. */
internal enum class UnpairStage {
    /** Under way. */
    UNPAIRING,

    /** Unpaired, but some of the app's key could not be deleted. */
    KEY_LEFT,
}

/**
 * The user's unpairing ([SetupAction.UNPAIR]), in [scope], which must allow blocking: leaving the
 * page does not cut it off. It ends the pairing the user had asked for ([forgetPairing]: its search
 * and its last problem are over), then has the app unpair ([unpair], `false` when some of the key is
 * still there). One at a time. One that fails otherwise leaves the page as before it, to ask again.
 */
internal class Unpairing(
    private val scope: CoroutineScope,
    private val forgetPairing: () -> Unit,
    private val unpair: suspend () -> Boolean,
) {
    private val current = MutableStateFlow<UnpairStage?>(null)

    /** Where the last one stands; `null` before any, and once the key was deleted too. */
    val state: StateFlow<UnpairStage?> = current.asStateFlow()

    /** The user unpairs; returns at once. Nothing more while one is under way. */
    fun start() {
        if (current.getAndUpdate { UnpairStage.UNPAIRING } == UnpairStage.UNPAIRING) return
        scope.launch {
            // Also when it failed otherwise: nothing stays under way for good.
            var stage: UnpairStage? = null
            try {
                forgetPairing()
                if (!unpair()) stage = UnpairStage.KEY_LEFT
            } finally {
                current.value = stage
            }
        }
    }
}
