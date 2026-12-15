package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The pairing tells an element by its identity under its parent, and its bounds only to pick among
 * several alike: an element that is the only one of its identity keeps its ref however its bounds
 * change. A tap at a point is checked by what takes it there, so it goes ahead when the element
 * there only grew, and is stale (MOVED) when another element takes the point now, even though
 * every element kept its ref.
 */
@RunWith(AndroidJUnit4::class)
class PairingBoundsTest {
    private val host = FakeHost()

    /** Made at the pixel (500, 501). */
    private val point = Target.Point(500, 250)

    private val edit = { bounds: Rect -> button("Edit", bounds, viewId = "edit") }
    private val share = { bounds: Rect -> button("Share", bounds, viewId = "share") }

    /**
     * Reads another screen first, so that refs are not the places of elements in a read; then
     * [planned], and [acted] as a screen and once more as the read the tap at [point], planned on
     * [planned], is made on. Whether every element kept its ref from [planned] to [acted], the
     * status and the gestures made.
     */
    private suspend fun TestScope.tap(
        planned: () -> Unit,
        acted: () -> Unit,
    ): String {
        val port = mainPort(host)
        host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
        port.snapshot()
        planned()
        val plannedShot = port.snapshot()
        acted()
        val actedShot = port.snapshot()
        acted()
        host.gestures.clear()

        val outcome = port.act(UiAction.Tap(point), plannedShot.id, judged = null)

        val gestures = host.gestures.map { (_, strokes) -> strokes.single().points }
        return "refs kept ${refs(plannedShot) == refs(actedShot)}, ${outcome.status}, gestures $gestures"
    }

    private fun refs(shot: ScreenSnapshot): Map<String?, String> =
        shot.elements.associate {
            it.resourceId to
                it.ref.value
        }

    @Test
    fun aTapGoesAheadWhenTheElementAtThePointOnlyGrew() =
        runTest {
            val seen =
                tap(
                    planned = { host.show(edit(Rect(450, 480, 550, 520))) },
                    acted = { host.show(edit(Rect(300, 470, 700, 530))) },
                )

            assertEquals("refs kept true, ${ActionOutcome.Status.Ok}, gestures [[${PixelPoint(500f, 501f)}]]", seen)
        }

    @Test
    fun aTapIsStaleWhenAnotherElementTakesThePointThoughEveryElementKeptItsRef() =
        runTest {
            // "Edit" moves off the point and "Share" grows over it; each is the only one of its
            // identity, so each keeps its ref.
            val seen =
                tap(
                    planned = { host.show(edit(Rect(450, 480, 550, 520)), share(Rect(600, 480, 700, 520))) },
                    acted = { host.show(edit(Rect(300, 480, 400, 520)), share(Rect(450, 480, 700, 520))) },
                )

            assertEquals("refs kept true, ${ActionOutcome.Status.StaleRef(StaleReason.MOVED)}, gestures []", seen)
        }
}
