package dev.phoneagent.app.ui.setup

import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupStep

/** Test tags of the setup's controls. */
internal object SetupTags {
    const val BANNER = "setup.banner"
    const val LIST = "setup.list"
    const val COPY = "setup.copy"

    /** The card of [step]. */
    fun step(step: SetupStep): String = "setup.step.${step.name}"

    /** The button for [action] on the card of [step]. */
    fun action(
        step: SetupStep,
        action: SetupAction,
    ): String = "setup.step.${step.name}.${action.name}"
}
