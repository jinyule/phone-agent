package dev.phoneagent.core.testing

/**
 * Fixed reasons the Android screen port gives in its outcomes. They are logged, and the model
 * reads one in the tool result when the outcome's read back is shown. Authored replay scenarios
 * script their ports with these, so the fixtures pin what the log and the model get; the app's
 * tests compare the port's real outcomes with the same constants. A change to the app's text fails
 * there: change it here too, then record the scenarios that use it.
 */
object PortTexts {
    /** Why an action on this app's own screens was refused (`ActionOutcome.Status.Refused`). */
    const val OWN_SCREENS: String = "PhoneAgent does not operate its own screens"

    /**
     * Why a swipe on the main display was not made: the display samples gestures more slowly now
     * than when the screen was read (`ActionOutcome.Status.Failed`).
     */
    const val SAMPLED_SLOWER: String =
        "the display now sends the moves of a swipe more slowly than when the screen was read, so the " +
            "swipe was not made"
}
