package dev.phoneagent.app.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.setup.CheckReport
import dev.phoneagent.app.model.setup.CheckStep
import dev.phoneagent.app.model.setup.ModelCheck
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.setup.ShortWindow
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelRole
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A listed window below the floor whose listed window or floor core left out (its text held the
 * key): the screen says why the model fails, without any number, in either language.
 */
@RunWith(AndroidJUnit4::class)
class ShortWindowResultTest {
    @get:Rule
    val compose = createComposeRule()

    /** The screen after a check failed for [short]; it shows the reason once and none of [numbers]. */
    private fun showsNoNumber(
        short: ShortWindow,
        vararg numbers: String,
    ) {
        val english = "the listing gives listed-model a context window below the smallest it is run with"
        val failed = CheckReport.Failed(CheckStep.LIST_MODELS, null, english, window = short)
        FakeSettingsScreen(
            compose,
            ProviderForm.start(null),
            run =
                RunState.Done(
                    SetupOutcome.Failed(listOf(ModelCheck(ModelId("m"), setOf(ModelRole.MAIN), failed, null))),
                ),
        )
        val shown = text(R.string.result_window_below_floor_hidden, "listed-model")
        compose.onAllNodes(hasText(shown)).assertCountEquals(1)
        (numbers.toList() + "null").forEach { compose.onAllNodes(hasText(it, substring = true)).assertCountEquals(0) }
    }

    @Test
    fun aListedWindowLeftOutIsNotShown() {
        showsNoNumber(ShortWindow(ModelId("listed-model"), null, FLOOR), "$FLOOR")
    }

    @Test
    fun aFloorLeftOutIsNotShown() {
        showsNoNumber(ShortWindow(ModelId("listed-model"), LISTED, null), "$LISTED")
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun aFloorLeftOutIsNotShownInChinese() {
        showsNoNumber(ShortWindow(ModelId("listed-model"), LISTED, null), "$LISTED")
    }
}

private const val LISTED = 149_999
private const val FLOOR = 150_000L
