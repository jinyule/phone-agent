package dev.phoneagent.app.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Making the hub, as MainActivity's onStart does on the main thread, finds neither the files nor
 * the no-backup directory (finding one makes it): its store finds them on its first read or write.
 * A plain [Application] has made neither yet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ToolServerHubDirectoryTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `making the hub makes neither directory`() {
        val dirs = listOf(File(app.dataDir, "files"), File(app.dataDir, "no_backup"))
        val before = dirs.map { it.exists() }
        ToolServerHub.of(app)
        assertEquals(listOf(listOf(false, false), listOf(false, false)), listOf(before, dirs.map { it.exists() }))
    }
}
