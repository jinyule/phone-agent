package dev.phoneagent.app.model

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.signin.AppSignIns
import dev.phoneagent.app.task.Tasks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** The app's process-wide services as [ModelServices.of] makes them. */
@RunWith(AndroidJUnit4::class)
class ModelServicesOfTest {
    @Test
    fun theAppsServicesGetNoDirectoryUntilTheFirstLoad() {
        val asked = CopyOnWriteArrayList<String>()
        val app =
            object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
                override fun getApplicationContext(): Context = this

                override fun getFilesDir(): File = super.getFilesDir().also { asked += "files" }

                override fun getNoBackupFilesDir(): File = super.getNoBackupFilesDir().also { asked += "no_backup" }
            }

        val services = ModelServices.of(app)
        val beforeLoad = asked.toList()
        runBlocking { services.reload() }

        assertEquals(listOf(emptySet(), setOf("files", "no_backup")), listOf(beforeLoad.toSet(), asked.toSet()))
    }

    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Other services for the app than its own. */
    private fun others() = ModelServices(lazyOf(app.filesDir), lazyOf(app.noBackupFilesDir), SoftwareCipher())

    private fun refusedOnce(whoAsked: (Context) -> Unit) {
        whoAsked(app)
        val others = others()
        val refused = runCatching { ModelServices.install(app, others) }.exceptionOrNull()
        assertTrue("$refused", refused is IllegalStateException)
        assertNotSame("nothing was installed", others, ModelServices.of(app))
    }

    @Test
    fun othersAreNotInstalledOnceTheAppsWereGiven() = refusedOnce { ModelServices.of(it) }

    @Test
    fun othersAreNotInstalledOnceTheSignInsWereMade() = refusedOnce { AppSignIns.of(it) }

    @Test
    fun othersAreNotInstalledOnceTheTasksWereMade() = refusedOnce { Tasks.of(it) }

    /** So a device test that installs local servers first has the app's pages sign in and ask models there. */
    @Test
    fun othersInstalledFirstAreTheOnesEveryoneIsGiven() {
        val local = others()
        ModelServices.install(app, local)
        AppSignIns.of(app)
        Tasks.of(app)
        assertSame(local, ModelServices.of(app))
    }
}
