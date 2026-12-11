package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

/**
 * An action by ref that the policy allowed on another screen than the one it was planned on
 * (`judged`: the re-check's S′ after an approval) goes ahead only when that screen gives the ref
 * to the same element of the fresh read as the planned one does; else it is stale and nothing is
 * done. Presses are in [PressTargetTest].
 */
@RunWith(AndroidJUnit4::class)
class JudgedRefTest {
    private val host = FakeHost()
    private val here = Rect(0, 200, 1000, 300)

    /**
     * A text field at [bounds]; [labelled] "Name", else with no text: unlabelled fields alike tell
     * the window's context nothing, so a second one leaves the first one's ref and context alone.
     */
    private fun field(
        bounds: Rect,
        labelled: Boolean = true,
    ): AccessibilityNodeInfo =
        node("android.widget.EditText", bounds) {
            isEditable = true
            viewIdResourceName = "$APP:id/field"
            if (labelled) {
                text = "old"
                contentDescription = "Name"
            }
        }

    /**
     * Shows a field at [here] and reads the snapshot typing into it is planned on, then shows
     * [judged] and reads the screen the policy judged the typing on, then shows fields at [now]
     * and types into the planned one by ref, telling the port the judged screen when [told].
     * Returns the outcome and the fields shown last.
     */
    private suspend fun TestScope.typeJudgedOn(
        judged: () -> AccessibilityNodeInfo,
        told: Boolean = true,
        now: List<Rect> = listOf(here),
        labelled: Boolean = true,
    ): Pair<ActionOutcome, List<AccessibilityNodeInfo>> {
        val port = mainPort(host)
        host.show(field(here, labelled))
        val planned = port.snapshot()
        host.show(judged())
        val allowed = port.snapshot()
        val shown = now.map { field(it, labelled) }
        host.show(*shown.toTypedArray())
        val ref = planned.elements.single { it.resourceId == "field" }.ref

        val outcome = port.act(UiAction.Type(Target.Ref(ref), "Ada"), planned.id, allowed.id.takeIf { told })

        return outcome to shown
    }

    @Test
    fun typingByRefIsStaleWhenTheJudgedScreenHadTheFieldElsewhere() =
        runTest {
            ShadowLog.clear()

            val (outcome, shown) = typeJudgedOn({ field(Rect(0, 900, 1000, 1000)) })

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.MOVED), outcome.status)
            // The log gets the ref, the screen ids and the reason only.
            val logged = ShadowLog.getLogsForTag(AndroidScreen.TAG).single().msg
            val line = Regex("""@e\d+ planned on s1 \(allowed on s2\) is stale: MOVED""")
            assertTrue(logged, line.matches(logged))
            assertTrue(
                "nothing typed",
                shown
                    .single()
                    .log.ids
                    .isEmpty(),
            )
        }

    @Test
    fun typingByRefIsStaleWhenTheJudgedScreenHadNoSuchElement() =
        runTest {
            val (outcome, shown) = typeJudgedOn({ button("OK", Rect(0, 900, 1000, 1000)) })

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.NOT_FOUND), outcome.status)
            assertTrue(
                "nothing typed",
                shown
                    .single()
                    .log.ids
                    .isEmpty(),
            )
        }

    @Test
    fun typingByRefIsStaleWhenTheJudgedScreenGivesTheRefToAnotherFieldOfTheRead() =
        runTest {
            // The only field moved down on S′ and kept its ref; now there is a field at each
            // place. The planned screen gives the ref to the upper one, S′ to the lower one.
            val there = Rect(0, 900, 1000, 1000)

            val (outcome, shown) =
                typeJudgedOn({ field(there, labelled = false) }, now = listOf(here, there), labelled = false)

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.MOVED), outcome.status)
            assertEquals(listOf(emptyList<Int>(), emptyList()), shown.map { it.log.ids })
        }

    @Test
    fun typingByRefIsStaleForTheReasonTheJudgedScreenGivesWhenItCannotFindTheFieldThere() =
        runTest {
            // The field S′ gives the ref to is neither of the two alike ones now: the planned
            // screen still finds its own, at the same place, but S′ cannot tell which one.
            val there = Rect(0, 900, 1000, 1000)
            val elsewhere = Rect(0, 1500, 1000, 1600)

            val (outcome, shown) =
                typeJudgedOn({ field(there, labelled = false) }, now = listOf(here, elsewhere), labelled = false)

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.AMBIGUOUS), outcome.status)
            assertEquals(listOf(emptyList<Int>(), emptyList()), shown.map { it.log.ids })
        }

    @Test
    fun withNoJudgedScreenTypingByRefIsStaleWhenTheReadItIsMadeOnNumbersTheFieldOtherwise() =
        runTest {
            // The planned screen finds its field at the same place, but the read the typing is
            // made on carries refs from the newer screen, which gave the ref to the other field:
            // that read could not be judged again by the planned ref.
            val there = Rect(0, 900, 1000, 1000)

            val (outcome, shown) =
                typeJudgedOn(
                    { field(there, labelled = false) },
                    told = false,
                    now = listOf(here, there),
                    labelled = false,
                )

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.MOVED), outcome.status)
            assertEquals(listOf(emptyList<Int>(), emptyList()), shown.map { it.log.ids })
        }

    @Test
    fun typingByRefGoesAheadWhenTheJudgedScreenHadTheFieldWhereItIs() =
        runTest {
            val (outcome, shown) = typeJudgedOn({ field(here) })

            assertTrue("not stale: $outcome", outcome.status !is ActionOutcome.Status.StaleRef)
            assertEquals(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                shown
                    .single()
                    .log.ids
                    .first(),
            )
        }

    @Test
    fun withNoJudgedScreenTypingByRefGoesWhereThePlannedOneSays() =
        runTest {
            val (outcome, shown) = typeJudgedOn({ field(Rect(0, 900, 1000, 1000)) }, told = false)

            assertTrue("not stale: $outcome", outcome.status !is ActionOutcome.Status.StaleRef)
            assertEquals(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                shown
                    .single()
                    .log.ids
                    .first(),
            )
        }
}
