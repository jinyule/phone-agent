package dev.phoneagent.app.setup

import android.app.Application
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [PrefsRepairLog]: the repairs' times in the setup's preferences, as a later process reads them. */
@RunWith(RobolectricTestRunner::class)
class PrefsRepairLogTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `the times written are what a later process reads, and none before any`() {
        val before = PrefsRepairLog(app).read()
        PrefsRepairLog(app).write(listOf(1_000, 61_000))
        assertRows(
            listOf(
                Triple("none yet", before, emptyList()),
                Triple("a later process", PrefsRepairLog(app).read(), listOf(1_000L, 61_000L)),
            ),
        )
    }

    @Test
    fun `what is no time reads as none, and the rest as they are`() {
        setupPrefs(app).edit(commit = true) { putString("a11y_repairs", "1000,x,,61000, 7") }
        assertRows(listOf(Triple("read", PrefsRepairLog(app).read(), listOf(1_000L, 61_000L))))
    }
}
