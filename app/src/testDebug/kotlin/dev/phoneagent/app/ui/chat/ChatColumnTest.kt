package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * How the chat's column shares the height between the status row, the composer and the prompts
 * ([ChatColumn]), with parts of set heights: each keeps what it needs up to an equal share, and in
 * turn takes what it is measured to need of what those after it do not keep, also where its
 * intrinsic height says less. The status row keeps at least its least height (the stop button's),
 * the composer giving way to it first, then the prompts.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatColumnTest {
    @get:Rule
    val compose = createComposeRule()

    private var cell by mutableStateOf(Cell())
    private var set = false

    /** The status row's least height, its stop button's, in dp. */
    private var stop = 0

    /** The heights of the status row, the composer and the prompts, in dp, in a column [tall] dp tall. */
    private fun heights(
        tall: Int,
        status: Int,
        composer: Int,
        prompts: Int,
        promptsSay: Int = prompts,
    ): Heights {
        cell = Cell(tall, Said(status, least = stop), Said(composer), Said(prompts, promptsSay))
        if (!set) {
            set = true
            compose.setContent {
                Box(Modifier.size(WIDTH.dp, cell.tall.dp)) {
                    ChatColumn(
                        banner = null,
                        conversation = {},
                        prompts = { Part(PROMPTS, cell.prompts) },
                        controls = {
                            Part(STATUS, cell.status)
                            Part(COMPOSER, cell.composer)
                        },
                    )
                }
            }
        }
        compose.waitForIdle()
        val density =
            ApplicationProvider
                .getApplicationContext<Context>()
                .resources.displayMetrics.density
        val (shownStatus, shownComposer, shownPrompts) =
            listOf(STATUS, COMPOSER, PROMPTS).map { (compose.heightOf(it) / density).toInt() }
        return Heights(status = shownStatus, composer = shownComposer, prompts = shownPrompts)
    }

    @Test
    fun eachTakesAllItNeedsWhereAllFits() =
        assertEquals(
            Heights(status = 56, composer = 64, prompts = 300),
            heights(tall = 600, status = 56, composer = 64, prompts = 300),
        )

    @Test
    fun thePromptsTakeWhatTheControlsLeave() =
        assertEquals(
            Heights(status = 56, composer = 64, prompts = 480),
            heights(tall = 600, status = 56, composer = 64, prompts = 1000),
        )

    @Test
    fun eachKeepsAnEqualShareWhereNoneFits() =
        assertEquals(
            Heights(status = 66, composer = 66, prompts = 66),
            heights(tall = 198, status = 152, composer = 88, prompts = 500),
        )

    @Test
    fun whatTheOthersDoNotKeepGoesToTheControlsFirst() =
        assertEquals(
            Heights(status = 50, composer = 150, prompts = 100),
            heights(tall = 300, status = 50, composer = 400, prompts = 400),
        )

    @Test
    fun whatTheOnesAfterDoNotNeedOfTheirShareIsLeftToThoseBefore() =
        assertEquals(
            Heights(status = 200, composer = 50, prompts = 50),
            heights(tall = 300, status = 200, composer = 50, prompts = 50),
        )

    /** Both the status row and the composer need more than their share: what the prompts leave is the status row's. */
    @Test
    fun whatIsLeftOverGoesToTheStatusRowBeforeTheComposer() =
        assertEquals(
            Heights(status = 200, composer = 100, prompts = 0),
            heights(tall = 300, status = 250, composer = 250, prompts = 0),
        )

    /** Prompts whose intrinsic height says less than they are measured to need still get all they need. */
    @Test
    fun thePromptsTakeWhatTheyNeedWhereTheirIntrinsicHeightSaysLess() =
        assertEquals(
            Heights(status = 56, composer = 64, prompts = 300),
            heights(tall = 600, status = 56, composer = 64, prompts = 300, promptsSay = 100),
        )

    /**
     * From where an equal share is all the stop button needs down to less than it needs: it stays
     * whole while there is height for it, the composer giving way to it down to nothing, then the
     * prompts.
     */
    @Test
    fun theStopButtonStaysWholeTheComposerGivingWayThenThePrompts() {
        stop = STOP
        val low = { tall: Int -> heights(tall, status = 150, composer = 88, prompts = 500) }

        assertEquals(
            listOf(
                Heights(status = 54, composer = 54, prompts = 54),
                Heights(status = 54, composer = 26, prompts = 40),
                Heights(status = 54, composer = 0, prompts = 26),
                Heights(status = 54, composer = 0, prompts = 6),
                Heights(status = 54, composer = 0, prompts = 0),
                Heights(status = 40, composer = 0, prompts = 0),
            ),
            LOW.map(low),
        )
        val composer = compose.onAllNodes(hasTestTag(COMPOSER)).fetchSemanticsNodes().single()
        assertEquals("composer placed with no height", false, composer.layoutInfo.isPlaced)
    }
}

/** A part [tag] that takes the height [said] says, no more than it is given. */
@Composable
private fun Part(
    tag: String,
    said: Said,
) {
    Layout(content = {}, modifier = Modifier.fillMaxWidth().testTag(tag), measurePolicy = said)
}

/** A column [tall] dp tall and what its parts need. */
private data class Cell(
    val tall: Int = 0,
    val status: Said = Said(0),
    val composer: Said = Said(0),
    val prompts: Said = Said(0),
)

/**
 * Takes [needs] dp, no more than it is given; says [says] dp as its intrinsic height and [least] dp
 * as its least one.
 */
private data class Said(
    private val needs: Int,
    private val says: Int = needs,
    private val least: Int = says,
) : MeasurePolicy {
    override fun MeasureScope.measure(
        measurables: List<Measurable>,
        constraints: Constraints,
    ): MeasureResult = layout(constraints.maxWidth, minOf(needs.dp.roundToPx(), constraints.maxHeight)) {}

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(
        measurables: List<IntrinsicMeasurable>,
        width: Int,
    ): Int = says.dp.roundToPx()

    override fun IntrinsicMeasureScope.minIntrinsicHeight(
        measurables: List<IntrinsicMeasurable>,
        width: Int,
    ): Int = least.dp.roundToPx()
}

/** Heights in dp. */
private data class Heights(
    val status: Int,
    val composer: Int,
    val prompts: Int,
)

private fun ComposeContentTestRule.heightOf(tag: String): Float =
    onAllNodes(hasTestTag(tag))
        .fetchSemanticsNodes()
        .single()
        .size.height
        .toFloat()

private const val WIDTH = 360

/** The stop button's height, in dp. */
private const val STOP = 54

/** From three times the stop button's height down to less than it, in dp. */
private val LOW = listOf(162, 120, 80, 60, STOP, 40)
private const val STATUS = "status"
private const val COMPOSER = "composer"
private const val PROMPTS = "prompts"
