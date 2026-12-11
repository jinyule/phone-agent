package dev.phoneagent.app.helper

import android.content.Context
import dev.phoneagent.app.R
import dev.phoneagent.privileged.handoff.HandoffContract

/**
 * The script that starts the helper from a computer on a phone without wireless debugging: the
 * user runs [command] with the phone on USB. [HelperHandoffProvider] gives it to the shell only,
 * so no other app can change what the shell runs; nothing is written to shared storage. The
 * script holds no secret; it makes its own nonce on the phone each time it runs (template
 * `res/raw/start_helper.sh`, the command's `res/raw/start_helper_command.txt`).
 */
class UsbStartScript(
    private val context: Context,
) {
    /** The script for this app. */
    fun render(): String = render(raw(R.raw.start_helper), context.packageName)

    /**
     * What the user runs on the computer: the shell copies the script out of the app's provider and
     * runs the copy only when the shell could write it and it ends in the script's last line.
     * Otherwise it says that copying failed and exits with 1 (`content` exits with 0 when it fails,
     * leaving the copy empty or cut; a copy the shell cannot write is an old one).
     */
    fun command(): String = command(raw(R.raw.start_helper_command), context.packageName)

    private fun raw(id: Int): String =
        context.resources.openRawResource(id).use { it.readBytes().toString(Charsets.UTF_8) }

    companion object {
        /** Path of the script in [HelperHandoffProvider], without the leading `/`. */
        const val SCRIPT_PATH: String = "start-helper.sh"

        /** [template], the phone's part of [command], for the app [packageName], quoted for `adb shell`. */
        internal fun command(
            template: String,
            packageName: String,
        ): String = "adb shell \"${template.trim().replace("@AUTHORITY@", HandoffContract.authority(packageName))}\""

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
