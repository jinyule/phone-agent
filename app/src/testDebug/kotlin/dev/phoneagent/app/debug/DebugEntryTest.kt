package dev.phoneagent.app.debug

import android.content.Context
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager.GET_PROVIDERS
import android.content.pm.PackageManager.GET_SERVICES
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.DEBUG_CLASSES
import dev.phoneagent.app.DEBUG_MODEL_AUTHORITY
import dev.phoneagent.app.DEBUG_TASK_AUTHORITY
import dev.phoneagent.app.declaredComponents
import dev.phoneagent.app.service.TaskService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The queries of `ReleaseHasNoDebugEntryTest` do find the debug entries in debug builds. */
@RunWith(AndroidJUnit4::class)
class DebugEntryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun theDebugManifestDeclaresTheModelProviderForTheShellOnly() {
        assertTrue(DebugModelConfigProvider::class.java.name in declaredComponents(context))

        @Suppress("DEPRECATION")
        val info = checkNotNull(context.packageManager.resolveContentProvider(DEBUG_MODEL_AUTHORITY, 0))
        assertEquals(DebugModelConfigProvider::class.java.name, info.name)
        assertTrue(info.exported)
        assertEquals("android.permission.DUMP", info.readPermission)
        assertEquals("android.permission.DUMP", info.writePermission)
    }

    @Test
    fun theDebugEntryAndTheTasksRunInTheAppsOneProcess() {
        // DebugRetries guards a debug request and a task start with a lock of the process.
        @Suppress("DEPRECATION") // Robolectric 4.17 only implements the int-flags overload for components.
        val info = context.packageManager.getPackageInfo(context.packageName, GET_SERVICES or GET_PROVIDERS)
        val components: List<ComponentInfo> = info.services.orEmpty().toList() + info.providers.orEmpty().toList()
        val processes = components.associate { it.name to it.processName }
        assertEquals(context.packageName, processes.getValue(DebugModelConfigProvider::class.java.name))
        assertEquals(context.packageName, processes.getValue(TaskService::class.java.name))
        assertEquals(setOf(context.packageName), processes.values.toSet())
    }

    @Test
    fun theDebugManifestDeclaresTheTaskProviderForTheShellOnly() {
        assertTrue(DebugTaskProvider::class.java.name in declaredComponents(context))

        @Suppress("DEPRECATION")
        val info = checkNotNull(context.packageManager.resolveContentProvider(DEBUG_TASK_AUTHORITY, 0))
        assertEquals(DebugTaskProvider::class.java.name, info.name)
        assertTrue(info.exported)
        assertEquals("android.permission.DUMP", info.readPermission)
        assertEquals("android.permission.DUMP", info.writePermission)
    }

    @Test
    fun theDebugClassesExist() {
        for (name in DEBUG_CLASSES) Class.forName(name)
    }
}
