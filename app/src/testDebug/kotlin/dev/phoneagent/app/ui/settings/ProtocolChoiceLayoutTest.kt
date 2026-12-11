package dev.phoneagent.app.ui.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.setup.ProviderForm
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The custom form's protocol chips on a narrow phone, with real text layout: each label keeps to
 * one line. Robolectric's fonts are not the device's, so widths are not compared, only lines.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProtocolChoiceLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun eachProtocolChipIsOneLineAt360dp() {
        FakeSettingsScreen(compose, ProviderForm.start(null))
        val labels = PROTOCOLS.map { text(it) }
        assertEquals(labels.associateWith { 1 }, labels.associateWith(::lines))
    }

    /** How many lines the chip label [label] is laid out in. */
    private fun lines(label: String): Int {
        compose.onNodeWithText(label).performScrollTo()
        val node = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config
            .getOrNull(SemanticsActions.GetTextLayoutResult)
            ?.action
            ?.invoke(layouts)
        return layouts.single().lineCount
    }
}

private val PROTOCOLS =
    listOf(R.string.form_protocol_chat, R.string.form_protocol_responses, R.string.form_protocol_anthropic)
