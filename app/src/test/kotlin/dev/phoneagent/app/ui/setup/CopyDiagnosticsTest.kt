package dev.phoneagent.app.ui.setup

import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [copyDiagnostics] where its marking starts; SetupDestinationTest covers the default SDK. */
@RunWith(RobolectricTestRunner::class)
class CopyDiagnosticsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `on Android 13 itself the copy is marked sensitive`() {
        copyDiagnostics(app, TEXT)
        val clip = checkNotNull(app.getSystemService(ClipboardManager::class.java).primaryClip)
        assertEquals(TEXT, clip.getItemAt(0).text.toString())
        assertEquals(true, clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
    }
}

private const val TEXT = "phoneagent-setup 1"
