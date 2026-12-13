package dev.phoneagent.core.testing

/**
 * Fixed reasons the Android screen port gives in its outcomes, which the model reads in the tool
 * result. Authored replay scenarios script their ports with these, so the fixtures pin the text
 * the model sees; the app's tests compare the port's real outcomes with the same constants. A
 * change to the app's text fails there: change it here too, then record the scenarios that use it.
 */
object PortTexts {
    /** Why an action on this app's own screens was refused (`ActionOutcome.Status.Refused`). */
    const val OWN_SCREENS: String = "PhoneAgent does not operate its own screens"
}
