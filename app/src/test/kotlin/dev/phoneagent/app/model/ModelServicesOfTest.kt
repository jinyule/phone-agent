package dev.phoneagent.app.model

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
}
