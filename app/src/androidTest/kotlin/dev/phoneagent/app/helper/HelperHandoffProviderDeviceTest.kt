package dev.phoneagent.app.helper

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phoneagent.privileged.handoff.HandoffContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * [HelperHandoffProvider] on a device, where the start script comes through a pipe (on the JVM it
 * is a file, so whether the app closes the pipe shows only here): the shell reads all of the script
 * and then the end of the file, as `content read` does in the command the app shows; the app's own
 * uid is refused. Needs no permission and no screen:
 * ```
 * adb -s <device> shell am instrument -w -e class dev.phoneagent.app.helper.HelperHandoffProviderDeviceTest \
 *     dev.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class HelperHandoffProviderDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val uri = "content://${HandoffContract.authority(app.packageName)}/${UsbStartScript.SCRIPT_PATH}"

    @Test
    fun theShellReadsTheWholeScriptAndThenTheEndOfTheFile() {
        val script = UsbStartScript(app).render().toByteArray(Charsets.UTF_8)
        val output = instrumentation.uiAutomation.executeShellCommand("content read --uri $uri")
        val read = ByteArrayOutputStream()
        val readFailure = AtomicReference<IOException>()
        val reader =
            thread(name = "content-read", isDaemon = true) {
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.copyTo(read) }
                } catch (e: IOException) {
                    // Thrown below once the reader has ended, instead of a mismatch it would cause.
                    readFailure.set(e)
                }
            }
        // Whether the reader ended is taken before the output is closed, which would end it.
        val ended =
            output.use {
                reader.join(DEADLINE_MS)
                !reader.isAlive
            }

        assertTrue("no end of the file after ${read.size()} of ${script.size} bytes", ended)
        readFailure.get()?.let { throw it }
        assertEquals(String(script, Charsets.UTF_8), read.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun theAppsOwnUidIsRefused() {
        val refused =
            assertThrows(SecurityException::class.java) {
                app.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.close()
            }
        assertEquals("only the shell may read the start script", refused.message)
    }

    private companion object {
        /** For the whole read: from starting the shell command to the end of its output. */
        const val DEADLINE_MS = 20_000L
    }
}
