package dev.phoneagent.app.task

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.settings.SettingsFixtures
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * A debug task's start finds the file of its saved retry count on the I/O dispatcher it is given,
 * not on the thread that starts the task (the main thread), seen through a context that records the
 * thread of every `getNoBackupFilesDir`.
 */
@RunWith(AndroidJUnit4::class)
class RetryOverrideDirectoryTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val seen = CopyOnWriteArrayList<String>()
    private val context =
        object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            override fun getNoBackupFilesDir(): File {
                seen += threadName()
                return super.getNoBackupFilesDir()
            }
        }

    @Test
    fun theSavedCountsDirectoryIsFoundOnTheIoDispatcher() {
        val pool = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
        try {
            runBlocking {
                withRetryOverride(
                    context,
                    { SettingsFixtures.settings() },
                    { it },
                    pool.asCoroutineDispatcher(),
                )
            }
        } finally {
            pool.shutdown()
        }
        assertEquals(listOf(IO_THREAD), seen)
    }
}

private const val IO_THREAD = "retries-io"

/** The current thread's name, without the coroutine that debug mode appends to it. */
private fun threadName(): String = Thread.currentThread().name.substringBefore(" @")
