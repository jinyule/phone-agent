package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.Direction
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

/**
 * A stop that lands in a query the port makes after the check let the action through, before
 * anything reached the device, leaves the device untouched from then on: the last look before
 * each touch, the focused field ENTER and typing without a target go to, how the main display
 * samples a swipe, the keyboard's connection ENTER goes through when the field's own action is not
 * taken. Each kind of action, its check answering `true`, cancelled in the first query of the
 * windows or the display after that (the second, for a tap the system refused and the helper makes,
 * past the look before the system's; the lookup of the keyboard's connection, for ENTER through
 * it); the cancellation is thrown, and nothing is done after it. Where that query is the read after
 * the action, the action was made before the stop.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [FocusShadow::class])
class StopAfterCheckTest {
    @After
    fun noFocus() {
        FocusShadow.focused = null
    }

    /** The display's nodes and what was done on the device. */
    private class Device {
        val host = FakeHost()
        val go = button("Go", Rect(200, 550, 800, 650), viewId = "go")
        val field =
            node("android.widget.EditText", Rect(100, 900, 900, 1000)) {
                text = "draft"
                isEditable = true
                isFocused = true
                viewIdResourceName = "$APP:id/field"
                addAction(AccessibilityAction.ACTION_IME_ENTER)
            }
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 1100, 1000, 1900)) {
                isScrollable = true
                addAction(AccessibilityAction.ACTION_SCROLL_DOWN)
                viewIdResourceName = "$APP:id/list"
            }.with(node("android.widget.TextView", Rect(0, 1100, 1000, 1200)) { text = "row" })
        val injected = ArrayList<Stroke>()
        val injector =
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

        /** IME actions sent through the keyboard's connection. */
        var editorActions = 0

        /** The keyboard's connection to the field, taking every IME action. */
        val ime =
            object : ImeConnection {
                override val editorPackage: String = APP

                override fun commit(
                    text: String,
                    replace: Boolean,
                ): Boolean = false

                override fun performEditorAction(): Boolean {
                    editorActions++
                    return true
                }

                override fun setSelection(
                    start: Int,
                    end: Int,
                ): Boolean = false

                override fun selection(): Pair<Int, Int>? = null

                override fun cursorAtEnd(): Boolean? = null

                override fun selectAll(): Boolean? = null

                override fun commitThroughEnd(text: String): Boolean = false
            }

        /** Called on each query of the windows, the display or the keyboard, with its kind, before it answers. */
        var onQuery: (Query) -> Unit = {}

        /** The host the port reads, every query of it going by [onQuery]. */
        val reading: ScreenHost =
            object : ScreenHost by host {
                override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
                    onQuery(Query.WINDOWS)
                    return host.windowsOn(displayId)
                }

                override fun touchOf(
                    displayId: Int,
                    size: Size,
                ): TouchSurface? {
                    onQuery(Query.DISPLAY)
                    return host.touchOf(displayId, size)
                }

                override fun gestureSampleMs(displayId: Int): Int? {
                    onQuery(Query.DISPLAY)
                    return host.gestureSampleMs(displayId)
                }

                override fun imeConnection(): ImeConnection? {
                    onQuery(Query.KEYBOARD)
                    return host.imeConnection()
                }
            }

        init {
            host.show(go, field, list)
            FocusShadow.focused = field
        }

        /** Everything that reached the device: gestures, global actions, node and IME actions, injections. */
        fun effects(): Int =
            host.gestures.size + host.globalActions.size + injected.size + editorActions +
                listOf<AccessibilityNodeInfo>(go, field, list).sumOf { it.log.actions.size }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // TestCoroutineScheduler.timeSource
    private fun TestScope.port(device: Device): AndroidScreen =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { device.reading },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options =
                AndroidScreen.Options(
                    injector = device.injector,
                    io = StandardTestDispatcher(testScheduler),
                    clock = testScheduler.timeSource,
                ),
        )

    /** What the port asks the host. */
    private enum class Query { WINDOWS, DISPLAY, KEYBOARD }

    /**
     * A kind of action, made by ref where it names one; [refused] the system refuses its gesture;
     * [keyboard] the field does not take its own IME action, and ENTER goes through the keyboard's
     * connection.
     */
    private class Kind(
        val name: String,
        val refused: Boolean = false,
        val keyboard: Boolean = false,
        val action: (ref: (String) -> ElementRef) -> UiAction,
    )

    private val kinds =
        listOf(
            Kind("BACK") { UiAction.Key(SystemKey.BACK) },
            Kind("HOME") { UiAction.Key(SystemKey.HOME) },
            Kind("ENTER") { UiAction.Key(SystemKey.ENTER) },
            Kind("ENTER through the keyboard's connection", keyboard = true) { UiAction.Key(SystemKey.ENTER) },
            Kind("tap at a point") { UiAction.Tap(Target.Point(500, 300)) },
            Kind("tap at a point the system refuses", refused = true) { UiAction.Tap(Target.Point(500, 300)) },
            Kind("long press at a point") { UiAction.Tap(Target.Point(500, 300), long = true) },
            Kind("tap by ref") { ref -> UiAction.Tap(Target.Ref(ref("go"))) },
            // The button takes no long click: a touch at its center.
            Kind("long press by ref") { ref -> UiAction.Tap(Target.Ref(ref("go")), long = true) },
            Kind("type by ref") { ref -> UiAction.Type(Target.Ref(ref("field")), "text") },
            Kind("type at a point") { UiAction.Type(Target.Point(500, 475), "text") },
            Kind("type without a target") { UiAction.Type(null, "text") },
            Kind("scroll without a target") { UiAction.Scroll(null, Direction.DOWN) },
            Kind("scroll by ref") { ref -> UiAction.Scroll(Target.Ref(ref("list")), Direction.DOWN) },
            Kind("swipe") { UiAction.Swipe(Target.Point(500, 700), Target.Point(500, 300), 300) },
        )

    /**
     * [kind] made on a fresh display, stopped in the query after its check that [kind] says: whether
     * that query came, whether the call threw the cancellation, and what reached the device after
     * the stop.
     */
    private suspend fun TestScope.stopped(kind: Kind): String {
        val device = Device()
        device.host.gestureAnswer = if (kind.refused) GestureAnswer.REFUSED else GestureAnswer.COMPLETED
        if (kind.keyboard) {
            device.host.ime = device.ime
            device.field.log.answer = { action, _ -> action != AccessibilityAction.ACTION_IME_ENTER.id }
        }
        val port = port(device)
        val planned = port.snapshot(SnapshotOptions())
        val action = kind.action { id -> planned.elements.single { it.resourceId == id }.ref }
        val stopIn = if (kind.refused) 2 else 1
        val counted = { query: Query -> !kind.keyboard || query == Query.KEYBOARD }
        var queried = 0
        var atStop = -1
        var returned = false
        val job =
            launch {
                port.act(action, planned.id, planned.id) {
                    val owner = currentCoroutineContext().job
                    device.onQuery = { query ->
                        if (counted(query) && ++queried == stopIn) {
                            atStop = device.effects()
                            owner.cancel()
                        }
                    }
                    true
                }
                returned = true
            }
        job.join()
        device.onQuery = {}
        val after = if (atStop < 0) "no stop" else "${device.effects() - atStop}"
        return "stopped ${queried >= stopIn} threw ${job.isCancelled && !returned} done after the stop $after"
    }

    @Test
    fun aStopInAQueryAfterTheCheckLeavesTheDeviceUntouchedFromThen() =
        runTest(timeout = 90.seconds) {
            val cells = LinkedHashMap<String, String>()
            for (kind in kinds) cells[kind.name] = stopped(kind)

            assertEquals(cells.mapValues { "stopped true threw true done after the stop 0" }, cells)
        }
}
