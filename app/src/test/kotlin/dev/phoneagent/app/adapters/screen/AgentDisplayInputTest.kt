package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.Direction
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Input on the agent display (WP14 D2, D3, D16): touches only through the helper's injection, never
 * an accessibility gesture, which a ROM may deliver to the user's screen; a refused click is not
 * made up for there either; HOME fails with its reason; the service's input connection, which may
 * be bound to the user's field on the main display, is never used.
 */
@RunWith(AndroidJUnit4::class)
class AgentDisplayInputTest {
    private val host = FakeHost(sizes = mapOf(AGENT_DISPLAY to Size(GEOMETRY.width, GEOMETRY.height)))
    private val timings = ScreenTimings()

    private class RecordingInjector(
        private val accept: Boolean = true,
    ) : InputInjector {
        val strokes = ArrayList<Pair<Int, Stroke>>()
        val keys = ArrayList<Pair<Int, SystemKey>>()

        override suspend fun stroke(
            displayId: Int,
            stroke: Stroke,
        ): Boolean {
            strokes += displayId to stroke
            return accept
        }

        override suspend fun key(
            displayId: Int,
            key: SystemKey,
        ): Boolean {
            keys += displayId to key
            return accept
        }
    }

    private fun onAgent(injector: InputInjector?) =
        Actuator(host, SurfaceRef(AGENT_DISPLAY, SurfaceKind.AGENT), GEOMETRY, timings, injector) { false }

    private val unchanged =
        object : ClickProbe {
            override fun nowMs(): Long = 0

            override suspend fun changed(): Boolean = false
        }

    private fun target(node: AccessibilityNodeInfo): NodeTarget = NodeTarget(node, Rect().also(node::getBoundsInScreen))

    /** The pixel center of [node]'s bounds, where a tap without a node to press goes. */
    private fun centerOf(node: AccessibilityNodeInfo): PixelPoint =
        Rect().also(node::getBoundsInScreen).let { PixelPoint(it.exactCenterX(), it.exactCenterY()) }

    @Test
    fun tapsSwipesAndScrollSwipesAreInjectedNeverAGesture() =
        runTest {
            val injector = RecordingInjector()
            val actuator = onAgent(injector)
            val plain = node("android.widget.TextView", Rect(100, 900, 500, 950))
            val list = node("android.widget.FrameLayout", Rect(0, 200, 1000, 1800))

            val results =
                listOf(
                    actuator.tapAt(PixelPoint(10f, 10f), long = false, look = LastLook.NONE),
                    actuator.tapAt(PixelPoint(10f, 10f), long = true, look = LastLook.NONE),
                    actuator.tap(centerOf(plain), press = null, long = false, probe = unchanged, look = LastLook.NONE),
                    actuator.swipe(PixelPoint(500f, 1500f), PixelPoint(500f, 500f), durationMs = 300),
                    actuator.scroll(target(list), Direction.DOWN),
                )

            assertEquals(List(5) { Actuator.Result.Done(Actuator.Via.INJECTED) }, results)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
            assertEquals(List(5) { AGENT_DISPLAY }, injector.strokes.map { it.first })
            assertEquals(listOf(PixelPoint(300f, 925f)), injector.strokes[2].second.points)
            assertEquals(
                listOf(timings.tapMs, timings.longPressMs),
                injector.strokes.take(2).map { it.second.durationMs },
            )
        }

    @Test
    fun withoutTheHelperOrWhenItRefusesATouchIsNotDoneAndNoGestureIsTried() =
        runTest {
            val none = onAgent(injector = null).tapAt(PixelPoint(10f, 10f), long = false, look = LastLook.NONE)
            val refused = onAgent(RecordingInjector(accept = false)).swipe(PixelPoint(1f, 1f), PixelPoint(2f, 2f), 100)

            assertEquals(Actuator.Result.NotDone("the tap needs the privileged helper on the background display"), none)
            assertEquals(Actuator.Result.NotDone("the privileged helper did not inject the swipe"), refused)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
        }

    @Test
    fun aRefusedClickIsNotMadeUpForWithAnInjectedTouch() =
        runTest {
            val injector = RecordingInjector()
            for (long in listOf(false, true)) {
                val button =
                    node("android.widget.Button", Rect(0, 0, 100, 100)) {
                        isClickable = true
                        isLongClickable = true
                    }
                button.log.answer = { _, _ -> false }

                val result =
                    onAgent(
                        injector,
                    ).tap(centerOf(button), press = button, long = long, probe = unchanged, look = LastLook.NONE)

                assertTrue("$result", result is Actuator.Result.NotDone)
            }
            assertEquals("no injected touch", emptyList<Pair<Int, Stroke>>(), injector.strokes)
            assertEquals("no gesture", emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
        }

    @Test
    fun homeFailsWithItsReasonWithoutAskingTheHelperAndBackIsInjected() =
        runTest {
            val injector = RecordingInjector()
            val actuator = onAgent(injector)

            val home = actuator.key(SystemKey.HOME, focusedField = null)
            val back = actuator.key(SystemKey.BACK, focusedField = null)

            assertEquals(
                Actuator.Result.NotDone(
                    "there is no home screen on the background display; use phone_launch to switch apps",
                ),
                home,
            )
            assertEquals(Actuator.Result.Done(Actuator.Via.INJECTED), back)
            assertEquals(listOf(AGENT_DISPLAY to SystemKey.BACK), injector.keys)
            assertEquals(emptyList<Int>(), host.globalActions)
        }

    @Test
    fun enterUsesOnlyTheFieldsOwnImeAction() =
        runTest {
            val ime = RecordingIme()
            host.ime = ime
            val withAction =
                node("android.widget.EditText", Rect(0, 0, 10, 10)) {
                    isEditable = true
                    isFocused = true
                    addAction(AccessibilityAction.ACTION_IME_ENTER)
                }
            val without =
                node("android.widget.EditText", Rect(0, 0, 10, 10)) {
                    isEditable = true
                    isFocused = true
                }

            assertEquals(Actuator.Result.Done(Actuator.Via.NODE), onAgent(null).enter(withAction))
            assertEquals(
                Actuator.Result.NotDone(
                    "the focused field has no keyboard action; tap the send or search button instead",
                ),
                onAgent(null).enter(without),
            )
            assertEquals(emptyList<String>(), ime.calls)
        }

    /** An input connection bound to the field's app that records every call. */
    private class RecordingIme : ImeConnection {
        val calls = ArrayList<String>()
        override val editorPackage: String? = APP

        override fun commit(
            text: String,
            replace: Boolean,
        ): Boolean = true.also { calls += "commit" }

        override fun performEditorAction(): Boolean = true.also { calls += "editorAction" }

        override fun setSelection(
            start: Int,
            end: Int,
        ): Boolean = true.also { calls += "setSelection" }

        override fun selection(): Pair<Int, Int>? = (0 to 0).also { calls += "selection" }

        override fun cursorAtEnd(): Boolean = true.also { calls += "cursorAtEnd" }

        override fun selectAll(): Boolean = true.also { calls += "selectAll" }

        override fun commitThroughEnd(text: String): Boolean = true.also { calls += "commitThroughEnd" }
    }

    private val bounds = Rect(0, 200, 1000, 300)

    /** Types into [field] on the agent display, aimed at the original node (see TypingOutcomeTest). */
    private suspend fun TestScope.typeOnAgent(
        field: AccessibilityNodeInfo,
        action: UiAction.Type,
    ): ActionOutcome {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels).with(field)
        host.windows = mapOf(AGENT_DISPLAY to listOf(window(root, id = 1, layer = 1)))
        val system = TestSystem()
        val analyzer = RefDiffAnalyzer()
        val surface = SurfaceRef(AGENT_DISPLAY, SurfaceKind.AGENT)
        val observer =
            ScreenObserver(surface, system, analyzer, AndroidScreen.sequentialSnapshotIds(), SnapshotHistory(keep = 8))
        val options = AndroidScreen.Options(timings, injector = RecordingInjector())
        val parts = PortParts(surface, system, analyzer, observer, options)
        val element = UiElement(ElementRef("e1"), ElementRole.INPUT, bounds = Bounds(0, 100, 999, 150))
        val identity = ElementIdentity(1, ElementRole.INPUT, resourceId = null, name = "Amount", context = null)
        val read = ReadElement(element, NodeTarget(field, Rect(bounds)), NodePlace(1, APP, null, 0), true, identity)
        val aim =
            Aim.AtElement(
                read,
                Planned(
                    SnapshotId("s1"),
                    element.ref,
                    Seen(
                        listOf(element),
                        emptyList(),
                        RefCarrier.Pairing(listOf(element.ref), emptySet(), emptySet()),
                        SnapshotDetail.BRIEF,
                        emptyMap(),
                    ),
                ),
            )
        val baseline = observer.baseline(host, GEOMETRY, SnapshotDetail.BRIEF)
        return ActionRun(parts, host, GEOMETRY, baseline, compareWith = null).perform(action, aim)
    }

    @Test
    fun typingNeverGoesThroughTheServicesInputConnection() =
        runTest {
            val ime = RecordingIme()
            host.ime = ime
            val field =
                node("android.widget.EditText", bounds) {
                    isEditable = true
                    isFocused = true
                    text = ""
                    contentDescription = "Amount"
                }
            field.log.answer = { id, _ -> id != AccessibilityNodeInfo.ACTION_SET_TEXT }

            val outcome = typeOnAgent(field, UiAction.Type(Target.Ref(ElementRef("e1")), "42"))

            val status = outcome.status as ActionOutcome.Status.Failed
            assertTrue(status.reason, status.reason.contains("ime_connection: not used on the background display"))
            assertEquals(emptyList<String>(), ime.calls)
        }

    private companion object {
        const val AGENT_DISPLAY = 11
    }
}
