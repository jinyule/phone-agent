package dev.phoneagent.app.helper

import android.content.ComponentName
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.privileged.handoff.HandoffBundles
import dev.phoneagent.privileged.handoff.HandoffContract
import dev.phoneagent.privileged.handoff.HelperOffer
import dev.phoneagent.privileged.handoff.Nonces
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowBinder
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class HelperHandoffProviderTest {
    private val authority = HandoffContract.authority("dev.phoneagent")
    private val provider = Robolectric.setupContentProvider(HelperHandoffProvider::class.java, authority)

    @After
    fun resetCaller() {
        ShadowBinder.reset()
    }

    private fun asCaller(uid: Int) {
        ShadowBinder.setCallingUid(uid)
        ShadowBinder.setCallingPid(FakeHelper.PID)
    }

    @Test
    fun manifestExportsTheProviderBehindAShellOnlyPermission() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val component = ComponentName(context, HelperHandoffProvider::class.java)

        // Robolectric 4.17 only implements the int-flags overload for providers.
        @Suppress("DEPRECATION")
        val info = context.packageManager.getProviderInfo(component, 0)
        assertEquals(authority, info.authority)
        assertTrue(info.exported)
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", info.readPermission)
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", info.writePermission)
        assertFalse(info.multiprocess)
    }

    @Test
    fun attachFromAnAppIsRejected() {
        asCaller(10_123)
        val extras =
            HandoffBundles.offer(
                Binder(),
                HelperOffer(10_123, FakeHelper.PID, true, Nonces.random(), "/x/base.apk", 1),
            )
        val reply = provider.call(HandoffContract.METHOD_ATTACH, null, extras)
        assertEquals(false, reply?.getBoolean(HandoffContract.KEY_ACCEPTED))
        assertEquals("NOT_SHELL", reply?.getString(HandoffContract.KEY_REASON))
    }

    @Test
    fun armAndStatusAreForTheShell() {
        asCaller(10_123)
        assertEquals(
            false,
            provider
                .call(
                    HandoffContract.METHOD_ARM,
                    Nonces.sha256Hex("x"),
                    null,
                )?.getBoolean(HandoffContract.KEY_ACCEPTED),
        )
        assertNull(provider.call(HandoffContract.METHOD_STATUS, null, null))

        asCaller(HandoffContract.SHELL_UID)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        Settings.Global.putString(context.contentResolver, Settings.Global.BOOT_COUNT, null)
        val noBoot = provider.call(HandoffContract.METHOD_ARM, Nonces.sha256Hex("x"), null)
        assertEquals(false, noBoot?.getBoolean(HandoffContract.KEY_ACCEPTED))
        assertTrue(noBoot?.getString(HandoffContract.KEY_REASON).orEmpty().contains("BOOT_COUNT"))

        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 2)
        assertEquals(
            true,
            provider
                .call(
                    HandoffContract.METHOD_ARM,
                    Nonces.sha256Hex("x"),
                    null,
                )?.getBoolean(HandoffContract.KEY_ACCEPTED),
        )
        assertNotNull(provider.call(HandoffContract.METHOD_STATUS, null, null)?.getString(HandoffContract.KEY_STATE))
    }

    @Test
    fun unknownMethodsReturnNothing() {
        asCaller(HandoffContract.SHELL_UID)
        assertNull(provider.call("exec", "id", null))
    }

    private fun open(
        path: String,
        mode: String,
    ): ParcelFileDescriptor? = provider.openFile(Uri.parse("content://$authority/$path"), mode)

    @Test
    fun theShellReadsTheStartScript() {
        asCaller(HandoffContract.SHELL_UID)
        val script = UsbStartScript(ApplicationProvider.getApplicationContext()).render().toByteArray(Charsets.UTF_8)

        val read = readAtLeast(open(SCRIPT, "r"), script.size)

        assertEquals(script.toString(Charsets.UTF_8), read.toString(Charsets.UTF_8))
    }

    @Test
    fun nobodyButTheShellOpensAnything() {
        for (uid in listOf(APP_UID, SYSTEM_UID)) {
            asCaller(uid)
            for ((path, mode) in listOf(SCRIPT to "r", SCRIPT to "rw", "other.sh" to "r")) {
                val refused = assertThrows("$uid $path $mode", SecurityException::class.java) { open(path, mode) }
                assertEquals("only the shell may read the start script", refused.message)
            }
        }
    }

    @Test
    fun theStartScriptIsReadOnly() {
        asCaller(HandoffContract.SHELL_UID)
        for (mode in listOf("w", "wt", "wa", "rw", "rwt")) {
            val refused = assertThrows(mode, FileNotFoundException::class.java) { open(SCRIPT, mode) }
            assertEquals("the start script is read-only", refused.message)
        }
    }

    @Test
    fun theStartScriptIsTheOnlyPath() {
        asCaller(HandoffContract.SHELL_UID)
        for (path in listOf("", "other.sh", "$SCRIPT.partial", "x/$SCRIPT", "$SCRIPT/x", "%2E%2E/$SCRIPT")) {
            val refused = assertThrows(path, FileNotFoundException::class.java) { open(path, "r") }
            assertEquals("no such file; the start script is /$SCRIPT", refused.message)
        }
    }

    @Test
    fun aWriterThatCannotStartLeavesNeitherEndOpen() {
        val ends = ParcelFileDescriptor.createPipe()
        val noThread = OutOfMemoryError("pthread_create failed")

        val thrown =
            assertThrows(OutOfMemoryError::class.java) {
                pipeFrom(byteArrayOf(1), start = { throw noThread }, pipe = { ends })
            }

        assertSame(noThread, thrown)
        assertEquals(listOf(false, false), ends.map { it.fileDescriptor.valid() })
    }

    @Test
    fun aReadEndThatFailsToCloseLeavesTheWriteEndClosedAndTheStartFailureThrown() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val notClosed = IOException("close failed")
        val noThread = OutOfMemoryError("pthread_create failed")
        val ends = arrayOf(failingToClose(read, notClosed), write)

        val thrown =
            try {
                assertThrows(OutOfMemoryError::class.java) {
                    pipeFrom(byteArrayOf(1), start = { throw noThread }, pipe = { ends })
                }
            } finally {
                read.close()
            }

        assertSame(noThread, thrown)
        assertEquals(listOf(notClosed), thrown.suppressed.toList())
        assertFalse(write.fileDescriptor.valid())
    }

    @Test
    fun aWriteEndThatFailsToCloseLeavesTheReadEndClosedAndTheStartFailureThrown() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val notClosed = IOException("close failed")
        val noThread = OutOfMemoryError("pthread_create failed")
        val ends = arrayOf(read, failingToClose(write, notClosed))

        val thrown =
            try {
                assertThrows(OutOfMemoryError::class.java) {
                    pipeFrom(byteArrayOf(1), start = { throw noThread }, pipe = { ends })
                }
            } finally {
                write.close()
            }

        assertSame(noThread, thrown)
        assertEquals(listOf(notClosed), thrown.suppressed.toList())
        assertFalse(read.fileDescriptor.valid())
    }

    /** [end], whose close throws [error] and leaves [end] open. */
    private fun failingToClose(
        end: ParcelFileDescriptor,
        error: IOException,
    ): ParcelFileDescriptor =
        object : ParcelFileDescriptor(end) {
            override fun close(): Unit = throw error
        }

    /**
     * At least [size] bytes from [file]. Robolectric's pipe is a temporary file, so a read that
     * comes before the provider's writer thread sees the end of the file: keep reading until then.
     */
    private fun readAtLeast(
        file: ParcelFileDescriptor?,
        size: Int,
    ): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(file) { "no file" }).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(size)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_SECONDS)
            while (out.size() < size && System.nanoTime() < deadline) {
                val read = input.read(buffer)
                if (read < 0) Thread.sleep(POLL_MILLIS) else out.write(buffer, 0, read)
            }
            out.toByteArray()
        }

    private companion object {
        const val SCRIPT = "start-helper.sh"
        const val APP_UID = 10_123
        const val SYSTEM_UID = 1000
        const val READ_SECONDS = 5L
        const val POLL_MILLIS = 10L
    }
}
