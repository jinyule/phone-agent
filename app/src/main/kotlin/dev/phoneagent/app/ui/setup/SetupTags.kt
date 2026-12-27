package dev.phoneagent.app.ui.setup

import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupStep

/** Test tags of the setup's controls. */
internal object SetupTags {
    const val BANNER = "setup.banner"
    const val LIST = "setup.list"
    const val COPY = "setup.copy"
    const val RUN_IN_FRONT = "setup.run_in_front"

    /** The row at the page's foot: its own actions and [COPY]. */
    const val PAGE_ACTIONS = "setup.page"

    /** What one of them did not get done, under that row. */
    const val NOTICE = "setup.page.notice"
    const val AGREEMENT = "setup.agreement"
    const val AGREE = "setup.agreement.start"
    const val PAIRING_CODE = "setup.pairing.code"
    const val PAIRING_PORT = "setup.pairing.port"
    const val PAIRING_SUBMIT = "setup.pairing.submit"
    const val PAIRING_WRONG = "setup.pairing.wrong"
    const val NOTIFICATIONS_ASK = "setup.notifications.ask"
    const val NOTIFICATIONS_SKIP = "setup.notifications.skip"
    const val DEVELOPER_OPTIONS_OPEN = "setup.developer_options.open"
    const val DEVELOPER_OPTIONS_CANCEL = "setup.developer_options.cancel"
    const val DEVELOPER_OPTIONS_CONTINUE = "setup.developer_options.continue"

    /** What asks before one of the page's own actions is done. */
    const val CONFIRM = "setup.confirm"
    const val CONFIRM_CANCEL = "setup.confirm.cancel"

    /** The card of [step]. */
    fun step(step: SetupStep): String = "setup.step.${step.name}"

    /** The button for [action] on the card of [step]. */
    fun action(
        step: SetupStep,
        action: SetupAction,
    ): String = "setup.step.${step.name}.${action.name}"

    /** The button for the page's own [action], at its foot. */
    fun page(action: SetupAction): String = "setup.page.${action.name}"
}
