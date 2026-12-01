package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.core.protocol.ClientTexts
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What the computer is told to have the user do on the phone names the phone's own buttons. */
@RunWith(AndroidJUnit4::class)
class ClientTextsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    @Config(qualifiers = "zh-rCN")
    fun thePausedTextNamesTheButtonThatAllowsTheComputerAgain() {
        val paused = ClientTexts().paused
        assertTrue(paused, "“${context.getString(R.string.toolserver_allow)}”" in paused)
    }
}
