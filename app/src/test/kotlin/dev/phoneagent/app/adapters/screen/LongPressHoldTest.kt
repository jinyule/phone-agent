package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.testing.AppGolden
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A long press made as a touch is held past the long-press time the display says, which the user
 * may set longer than any fixed hold. If the required hold including the margin exceeds the cap,
 * no touch is made. An enabled element marked for long clicks still takes its own action by ref.
 * The reason the model reads is in
 * `main-display/long-press-hold.expected.txt`.
 */
@RunWith(AndroidJUnit4::class)
class LongPressHoldTest {
    private val sizes =
        mapOf(0 to Size(GEOMETRY.width, GEOMETRY.height), AGENT to Size(GEOMETRY.width, GEOMETRY.height))
    private val host = FakeHost(sizes = sizes)

    /** Strokes the helper was asked to make. */
    private val injected = ArrayList<Stroke>()

    private val injector =
        object : InputInjector {
            override suspend fun stroke(
                displayId: Int,
                stroke: Stroke,
            ): Boolean = injected.add(stroke)

            override suspend fun key(
                displayId: Int,
                key: SystemKey,
            ): Boolean = false
        }

    /** The display's long-press time, `null` when the display does not say how it takes touches. */
    private var longPressMs: Int? = null

    private val reading: ScreenHost =
        object : ScreenHost by host {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface? = longPressMs?.let { TouchSurface(size.width, size.height, 21, it) }
        }

    /** What a press came to, and how long each touch of it was held. */
    private data class Pressed(
        val status: ActionOutcome.Status,
        val heldMs: List<Long>,
    )

    private val pressable = Target.Point(250, 525)

    /**
     * Presses a button that takes no long click, on a display of [kind] whose long-press time is
     * [timeMs] when the press is planned and [thenMs] when it is made.
     */
    private suspend fun TestScope.press(
        timeMs: Int?,
        kind: SurfaceKind = SurfaceKind.MAIN,
        long: Boolean = true,
        byRef: Boolean = false,
        thenMs: Int? = timeMs,
    ): Pressed {
        host.gestures.clear()
        injected.clear()
        longPressMs = timeMs
        val display = if (kind == SurfaceKind.MAIN) 0 else AGENT
        val button = button("OK", Rect(0, 1000, 500, 1100))
        host.windows = mapOf(display to listOf(window(button, id = 1, layer = 1, displayId = display)))
        val port = port(SurfaceRef(display, kind))
        val planned = port.snapshot()
        longPressMs = thenMs
        val target = if (byRef) Target.Ref(planned.elements.single { it.name == "OK" }.ref) else pressable
        val status = port.act(UiAction.Tap(target, long = long), planned.id, null).status
        return Pressed(
            status,
            host.gestures.flatMap { it.second }.map { it.durationMs } + injected.map { it.durationMs },
        )
    }

    private fun TestScope.port(surface: SurfaceRef): AndroidScreen =
        AndroidScreen(
            surface = surface,
            connection = { reading },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(injector = injector, io = StandardTestDispatcher(testScheduler)),
        )

    private fun held(ms: Long): Pressed = Pressed(ActionOutcome.Status.Ok, listOf(ms))

    @Test
    fun aLongPressIsHeldPastTheDisplaysLongPressTime() =
        runTest {
            val times = listOf(null, 1, 400, 500, 501, 1_000, 1_500)

            val seen = times.map { press(it) }

            assertEquals(listOf(800L, 800, 800, 800, 801, 1_300, 1_800).map(::held), seen)
        }

    @Test
    fun soIsOneTheHelperMakesAndOneByRef() =
        runTest {
            val seen = listOf(press(1_500, SurfaceKind.AGENT), press(1_500, byRef = true))

            assertEquals(listOf(held(1_800), held(1_800)), seen)
        }

    @Test
    fun itIsHeldByTheTimeSetWhenItIsMadeNotWhenItWasPlanned() =
        runTest {
            val seen = listOf(press(400, thenMs = 1_500), press(1_500, thenMs = 400), press(1_500, thenMs = null))

            assertEquals(listOf(held(1_800), held(800), held(800)), seen)
        }

    @Test
    fun aTapIsAsShortOnAnyDisplay() =
        runTest {
            val seen = listOf(400, 1_500, 60_000).map { press(it, long = false) }

            assertEquals(List(3) { held(60) }, seen)
        }

    @Test
    fun aLongPressThatWouldHaveToBeHeldTooLongIsNotMade() =
        runTest {
            val seen =
                listOf(
                    press(4_700),
                    press(4_701),
                    press(Int.MAX_VALUE),
                    press(4_701, SurfaceKind.AGENT),
                    press(4_701, byRef = true),
                )

            val notMade = seen[1]
            assertEquals(held(5_000), seen[0])
            assertEquals(emptyList<Long>(), notMade.heldMs)
            assertEquals(List(4) { notMade }, seen.drop(1))
            val reason = notMade.status.toString()
            AppGolden.assertMatches("main-display/long-press-hold.expected.txt", reason)
        }

    @Test
    fun onlyAnEnabledLongClickableElementCanTakeTheActionWhenTheGestureWouldExceedTheCap() =
        runTest {
            val skipped = press(4_701)
            for (enabled in listOf(true, false)) {
                val button = button("OK", Rect(0, 1000, 500, 1100))
                button.isEnabled = enabled
                button.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
                host.show(button)
                val port = port(SurfaceRef(0, SurfaceKind.MAIN))
                val screen = port.snapshot()
                val element = screen.elements.single { it.name == "OK" }
                val action = UiAction.Tap(Target.Ref(element.ref), long = true)

                val status = port.act(action, screen.id, screen.id).status

                val states = setOf(ElementState.CLICKABLE, ElementState.LONG_CLICKABLE)
                assertEquals(if (enabled) states else states + ElementState.DISABLED, element.states)
                assertEquals(if (enabled) ActionOutcome.Status.Ok else skipped.status, status)
                val expected = if (enabled) listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK) else emptyList()
                assertEquals(expected, button.log.ids)
                assertEquals(0, host.gestures.size + injected.size)
            }
        }

    private companion object {
        const val AGENT = 7
    }
}
