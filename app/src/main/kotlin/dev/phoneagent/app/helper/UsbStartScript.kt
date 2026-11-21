package dev.phoneagent.app.helper

import android.content.Context
import dev.phoneagent.app.R
import dev.phoneagent.privileged.handoff.HandoffContract
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * The script that starts the helper from a computer on a phone without wireless debugging: the
 * user runs [command] (`adb shell sh …`) with the phone on USB. The script holds no secret; it makes
 * its own nonce on the phone each time it runs (template `res/raw/start_helper.sh`).
 */
class UsbStartScript(
    private val context: Context,
) {
    /** The script for this app. */
    fun render(): String = render(template(), context.packageName)

    /**
     * Writes the script to [FILE_NAME] in the app's external files directory and returns that file;
     * null when the directory is not available (shared storage not mounted). A script already there
     * is replaced in one rename, so a run that starts meanwhile reads the old or the new one, never a
     * mix. Does disk I/O; throws [java.io.IOException] when the write fails.
     */
    fun write(): File? {
        val dir = context.getExternalFilesDir(null) ?: return null
        val script = File(dir, FILE_NAME)
        val partial = File(dir, "$FILE_NAME.partial")
        partial.writeText(render())
        Files.move(partial.toPath(), script.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        return script
    }

    private fun template(): String =
        context.resources.openRawResource(R.raw.start_helper).use { it.readBytes().toString(Charsets.UTF_8) }

    companion object {
        /** Name of the written script. */
        const val FILE_NAME: String = "start-helper.sh"

        /** What the user runs on the computer for the [script] written by [write]. */
        fun command(script: File): String = "adb shell sh ${script.absolutePath}"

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
