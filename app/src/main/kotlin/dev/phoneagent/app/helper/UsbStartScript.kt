package dev.phoneagent.app.helper

import android.content.Context
import dev.phoneagent.app.R
import dev.phoneagent.privileged.handoff.HandoffContract

/**
 * The script that starts the helper from a computer on a phone without wireless debugging: the
 * user runs [command] with the phone on USB. [HelperHandoffProvider] gives it to the shell only,
 * so no other app can change what the shell runs; nothing is written to shared storage. The
 * script holds no secret; it makes its own nonce on the phone each time it runs (template
 * `res/raw/start_helper.sh`).
 */
class UsbStartScript(
    private val context: Context,
) {
    /** The script for this app. */
    fun render(): String = render(template(), context.packageName)

    private fun template(): String =
        context.resources.openRawResource(R.raw.start_helper).use { it.readBytes().toString(Charsets.UTF_8) }

    companion object {
        /** Path of the script in [HelperHandoffProvider], without the leading `/`. */
        const val SCRIPT_PATH: String = "start-helper.sh"

        /** Where [command] puts the script on the phone: only the shell and root can write there. */
        const val PHONE_COPY: String = "/data/local/tmp/pa-start.sh"

        /**
         * What the user runs on the computer for the app [packageName]: the shell copies the script
         * out of the app's provider, then runs that copy.
         */
        fun command(packageName: String): String =
            "adb shell \"content read --uri content://${HandoffContract.authority(packageName)}/$SCRIPT_PATH" +
                " > $PHONE_COPY && sh $PHONE_COPY\""

        /** [template] with the names of the app [packageName] filled in. */
        internal fun render(
            template: String,
            packageName: String,
        ): String =
            template
                .replace("@PACKAGE@", packageName)
                .replace("@AUTHORITY@", HandoffContract.authority(packageName))
                .replace("@PROCESS@", HandoffContract.processName(packageName))
                .replace("@HELPER_MAIN@", HandoffContract.HELPER_MAIN_CLASS)
    }
}
