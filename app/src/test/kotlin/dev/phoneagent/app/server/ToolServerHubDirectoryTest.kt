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
 * the no-backup directory (finding one makes it): its store finds them on its first read or write,
 * the settings in the one and the token's digest in the other. A plain [Application] has made
 * neither yet.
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

    @Test
    fun `the hub keeps its settings in files and the token's digest in no_backup`() {
        val store = ToolServerHub.of(app).store
        store.save(ToolServerSettings())
        store.newToken()
        val paths =
            listOf("settings.json", "token.sha256").map { name ->
                listOf("files", "no_backup").map { "$it/toolserver/$name" }
            }
        assertEquals(
            listOf(listOf(true, false), listOf(false, true)),
            paths.map { both -> both.map { File(app.dataDir, it).exists() } },
        )
    }
}
