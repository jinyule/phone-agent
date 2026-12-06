package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The user's choice of where tasks run, kept across reads. */
@RunWith(AndroidJUnit4::class)
class TaskPrefsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun tasksRunOnTheMainDisplayOnlyOnceTheUserSaysSoAndUntilTheyTakeItBack() {
        val before = TaskPrefs(context).onMain

        TaskPrefs(context).onMain = true
        val chosen = TaskPrefs(context).onMain
        TaskPrefs(context).onMain = false
        val takenBack = TaskPrefs(context).onMain

        assertEquals(listOf(false, true, false), listOf(before, chosen, takenBack))
    }
}
