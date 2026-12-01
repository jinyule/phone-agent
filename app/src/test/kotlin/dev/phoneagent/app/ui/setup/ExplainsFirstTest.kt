package dev.phoneagent.app.ui.setup

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.setup.assertRows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/**
 * Whether "pair" explains the notification before the system asks (decisions 11-21 04:0x): not
 * once the user denied it for good, which only the note that the system asked before together
 * with no rationale tells apart from never asked.
 */
@RunWith(AndroidJUnit4::class)
class ExplainsFirstTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

    private fun explains(
        asked: Boolean,
        rationale: Boolean,
    ): Boolean {
        shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(NOTIFICATIONS, rationale)
        return explainsFirst(activity, activity, asked)
    }

    @Test
    fun `pair explains first unless the permission is granted, or denied for good`() {
        val rows =
            listOf(
                Triple("never asked", explains(asked = false, rationale = false), true),
                // Asked where nothing noted it: an earlier release, say.
                Triple("not noted, a rationale", explains(asked = false, rationale = true), true),
                Triple("asked, denied once", explains(asked = true, rationale = true), true),
                Triple("asked, denied for good", explains(asked = true, rationale = false), false),
                Triple("no activity to tell, asked", explainsFirst(app, null, asked = true), true),
            )
        shadowOf(app).grantPermissions(NOTIFICATIONS)
        assertRows(rows + Triple("granted", explains(asked = false, rationale = false), false))
    }
}

private const val NOTIFICATIONS = Manifest.permission.POST_NOTIFICATIONS
