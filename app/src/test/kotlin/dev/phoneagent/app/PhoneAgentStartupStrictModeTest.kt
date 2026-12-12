package dev.phoneagent.app

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.os.StrictMode
import android.os.strictmode.DiskReadViolation
import android.os.strictmode.DiskWriteViolation
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.BuiltinAdb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val WAIT_S = 20L

/** The static field behind `BuiltinAdb.of`. */
private const val CLIENT = "instance"

/** Exercises cold app storage under the main thread policy before the process has started its helper. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PhoneAgentStartupStrictModeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val storage = StorageChecks(app)

    @Test
    fun applicationOnCreateLeavesDiskIoToTheBackground() {
        val starting = PhoneAgentApplication()
        ReflectionHelpers.callInstanceMethod<Unit>(
            starting,
            "attach",
            ClassParameter.from(Context::class.java, storage),
        )

        // An earlier test class in this sandbox may have made the process-wide client and loaded its
        // preferences already: the start would then open no storage, on whichever thread it ran.
        val earlier = ReflectionHelpers.getStaticField<BuiltinAdb?>(BuiltinAdb::class.java, CLIENT)
        ReflectionHelpers.setStaticField(BuiltinAdb::class.java, CLIENT, null)
        val violation: Throwable?
        val started: Boolean
        try {
            violation = diskViolation(reads = true, writes = true, action = starting::onCreate)
            started = storage.preferencesOpened.await(WAIT_S, TimeUnit.SECONDS)
        } finally {
            // The start has made its client by now, over this test's storage; later tests get back
            // the one they had. The client's lock keeps a client still being made from following.
            synchronized(BuiltinAdb.Companion) {
                ReflectionHelpers.setStaticField(BuiltinAdb::class.java, CLIENT, earlier)
            }
        }
        assertNull("main-thread I/O in Application.onCreate", violation)
        assertTrue("the start read the pairing record through this test's storage", started)
    }

    @Test
    fun constructingTheClientDoesNotCreateTheIdentityDirectory() {
        assertNull("main-thread I/O creating the identity directory", diskViolation(writes = true) { createClient() })
    }

    @Test
    fun constructingTheClientDoesNotOpenThePairingPreferences() {
        // StrictMode stops on the first violation. Detect only reads here to check preferences on their own.
        assertNull("main-thread I/O opening pairing preferences", diskViolation(reads = true) { createClient() })
    }

    @Test
    fun thePolicyDetectsAFrameworkDirectoryWrite() {
        val control = File(app.cacheDir, "strictmode-control").path
        assertTrue(diskViolation(writes = true) { Os.mkdir(control, OsConstants.S_IRWXU) } is DiskWriteViolation)
    }

    @Test
    fun thePolicyDetectsOpeningPreferencesThroughTheCheckedStorage() {
        val read = diskViolation(reads = true) { storage.getSharedPreferences("control", Context.MODE_PRIVATE) }
        assertTrue("$read", read is DiskReadViolation)
    }

    @Test
    fun thePolicyDetectsTakingTheNoBackupDirectoryThroughTheCheckedStorage() {
        val write = diskViolation(writes = true) { storage.noBackupFilesDir }
        assertTrue("$write", write is DiskWriteViolation)
    }

    /** Starts with a cold client even when Robolectric reuses the app's loaded classes. */
    private fun createClient(): BuiltinAdb =
        ReflectionHelpers.callInstanceMethod(
            BuiltinAdb.Companion,
            "create",
            ClassParameter.from(Context::class.java, storage),
        )

    private fun diskViolation(
        reads: Boolean = false,
        writes: Boolean = false,
        action: () -> Unit,
    ): Throwable? {
        assertEquals(Looper.getMainLooper().thread, Thread.currentThread())
        val old = StrictMode.getThreadPolicy()
        val policy = StrictMode.ThreadPolicy.Builder().penaltyDeath()
        if (reads) policy.detectDiskReads()
        if (writes) policy.detectDiskWrites()
        StrictMode.setThreadPolicy(policy.build())
        val failed =
            try {
                runCatching(action).exceptionOrNull()
            } finally {
                StrictMode.setThreadPolicy(old)
            }
        val cause = failed?.cause
        if (cause is DiskReadViolation || cause is DiskWriteViolation) return cause
        if (failed != null) throw failed
        return null
    }

    /** Robolectric's directory and preference I/O can bypass BlockGuard through java.io. */
    private class StorageChecks(
        base: Context,
    ) : ContextWrapper(base) {
        /** Released once preferences were asked for, on any thread. */
        val preferencesOpened = CountDownLatch(1)

        override fun getApplicationContext(): Context = this

        override fun getNoBackupFilesDir(): File {
            ReflectionHelpers.callStaticMethod<Unit>(StrictMode::class.java, "noteDiskWrite")
            return super.getNoBackupFilesDir()
        }

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            preferencesOpened.countDown()
            ReflectionHelpers.callStaticMethod<Unit>(StrictMode::class.java, "noteDiskRead")
            return super.getSharedPreferences(name, mode)
        }
    }
}
