package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.os.Bundle
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import kotlin.time.Duration.Companion.seconds

/**
 * [FocusShadow]'s input focus, and every refresh of a node going by [onRefresh], with the node,
 * before it answers.
 */
@Implements(AccessibilityNodeInfo::class)
class StopShadow : ShadowAccessibilityNodeInfo() {
    @Suppress("VarCouldBeVal") // Robolectric sets it.
    @RealObject
    private lateinit var real: AccessibilityNodeInfo

    @Implementation
    fun findFocus(
        @Suppress("UNUSED_PARAMETER") focus: Int,
    ): AccessibilityNodeInfo? = FocusShadow.focused

    @Implementation
    override fun refresh(): Boolean = true.also { onRefresh(real) }

    companion object {
        /** Called on every refresh of a node, with it. */
        var onRefresh: (AccessibilityNodeInfo) -> Unit = {}
    }
}

/**
 * A stop that lands after the check let the action through leaves the device untouched from then
 * on: in a query the port makes before anything reached the device (the last look before each
 * touch, the focused field ENTER and typing without a target go to, how the main display samples a
 * swipe, the keyboard's connection ENTER goes through when the field's own action is not taken),
 * or in a call to the device that another follows in the same action (typing, then the submit).
 * Each kind of action, its check answering `true`, cancelled where it says: by default in the first
 * query of the windows, the display or the keyboard after the check; the cancellation is thrown,
 * and nothing is done after it. Where that query is the read after the action, the action was made
 * before the stop.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [StopShadow::class])
class StopAfterCheckTest {
    @After
    fun noFocus() {
        FocusShadow.focused = null
        StopShadow.onRefresh = {}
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
        private val nodes = listOf(go, field, list)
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

        /** Node actions refused, by id; any other is taken, a selection then made on the node. */
        val refuses = HashSet<Int>()

        /** Whether the field then shows the text SET_TEXT gives it; else it keeps its own. */
        var showsTyped = false

        /** Calls through the keyboard's connection that edit the field or act on it, by name. */
        val imeCalls = ArrayList<String>()

        /** Whether the connection moves the cursor, and where it says the selection is. */
        var imeMovesCursor = false
        var imeSelection: Pair<Int, Int>? = null

        /** The keyboard's connection to the field, taking every call. */
        val ime =
            object : ImeConnection {
                override val editorPackage: String = APP

                override fun commit(
                    text: String,
                    replace: Boolean,
                ): Boolean = imeCall("commit")

                override fun performEditorAction(): Boolean = imeCall("editor action")

                override fun setSelection(
                    start: Int,
                    end: Int,
                ): Boolean = imeCall("selection") && imeMovesCursor

                override fun selection(): Pair<Int, Int>? = imeSelection

                override fun cursorAtEnd(): Boolean? = null

                override fun selectAll(): Boolean = imeCall("select all")

                override fun commitThroughEnd(text: String): Boolean = imeCall("commit through end")
            }

        /** Texts put on the clipboard; whether it can be read, so that a paste is tried and the clip put back. */
        val clips = ArrayList<String>()
        var clipboardReadable = false
        val system =
            TestSystem().apply {
                clipboard =
                    object : ClipboardAccess {
                        override fun save(): SavedClip? {
                            onEvent(At.CLIPBOARD)
                            return SavedClip(null).takeIf { clipboardReadable }
                        }

                        override fun put(
                            text: String,
                            sensitive: Boolean,
                        ): Boolean {
                            clips += text
                            onEvent(At.CLIP)
                            return true
                        }

                        override fun restore(saved: SavedClip): Boolean = true
                    }
            }

        /** Called on each query the port makes and each call to the device, with its kind, before it answers. */
        var onEvent: (At) -> Unit = {}

        /** The host the port reads, every query of it going by [onEvent]. */
        val reading: ScreenHost =
            object : ScreenHost by host {
                override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
                    onEvent(At.WINDOWS)
                    return host.windowsOn(displayId)
                }

                override fun touchOf(
                    displayId: Int,
                    size: Size,
                ): TouchSurface? {
                    onEvent(At.DISPLAY)
                    return host.touchOf(displayId, size)
                }

                override fun gestureSampleMs(displayId: Int): Int? {
                    onEvent(At.DISPLAY)
                    return host.gestureSampleMs(displayId)
                }

                override fun imeConnection(): ImeConnection? {
                    onEvent(At.KEYBOARD)
                    return host.imeConnection()
                }
            }

        init {
            host.show(go, field, list)
            FocusShadow.focused = field
            for (node in nodes) node.log.answer = { action, args -> answer(node, action, args) }
            host.onGesture = { onEvent(At.GESTURE) }
            StopShadow.onRefresh = { node ->
                // A copy the port read the field by shows what the field does now, as on a device.
                if (node == field) {
                    node.text = field.text
                    node.setTextSelection(field.textSelectionStart, field.textSelectionEnd)
                }
                onEvent(At.REFRESH)
            }
        }

        /**
         * Everything that reached the device: gestures, global actions, node and IME calls, clips put
         * on the clipboard, injections. The user's clip put back after a paste is not counted: it is
         * put back after a stop too.
         */
        fun effects(): Int =
            host.gestures.size + host.globalActions.size + injected.size + imeCalls.size + clips.size +
                nodes.sumOf { it.log.actions.size }

        private fun answer(
            node: AccessibilityNodeInfo,
            action: Int,
            args: Bundle?,
        ): Boolean {
            val taken = action !in refuses
            if (taken && showsTyped && action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                node.text = args?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
            }
            if (taken && args != null && action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                node.setTextSelection(
                    args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT),
                    args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT),
                )
            }
            onEvent(At.NODE)
            return taken
        }

        private fun imeCall(name: String): Boolean {
            imeCalls += name
            onEvent(At.IME)
            return true
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // TestCoroutineScheduler.timeSource
    private fun TestScope.port(device: Device): AndroidScreen =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { device.reading },
            system = device.system,
            analyzer = RefDiffAnalyzer(),
            options =
                AndroidScreen.Options(
                    injector = device.injector,
                    io = StandardTestDispatcher(testScheduler),
                    clock = testScheduler.timeSource,
                ),
        )

    /** The [nth] of the queries and calls of [at] after the check. */
    private class Stop(
        val at: Set<At>,
        val nth: Int = 1,
    )

    /**
     * A kind of action, made by ref where it names one, on a [Device] as [setup] leaves it, stopped
     * where [stop] says.
     */
    private class Kind(
        val name: String,
        val stop: Stop = Stop(looks),
        val setup: Device.() -> Unit = {},
        val action: (ref: (String) -> ElementRef) -> UiAction,
    )

    /** The field takes typing and shows it; through the keyboard's connection, ENTER only there. */
    private fun Device.submitted(keyboard: Boolean) {
        showsTyped = true
        if (keyboard) {
            host.ime = ime
            refuses += AccessibilityAction.ACTION_IME_ENTER.id
        }
    }

    /**
     * The field refuses SET_TEXT, so typing goes on to the next levels: through the keyboard's
     * connection ([keyboard]), else by pasting.
     */
    private fun Device.refusesTyping(keyboard: Boolean) {
        refuses += AccessibilityNodeInfo.ACTION_SET_TEXT
        if (keyboard) host.ime = ime else clipboardReadable = true
    }

    /** Typing by ref into the field, the text replacing its own or added at its end. */
    private fun typing(append: Boolean = false): (ref: (String) -> ElementRef) -> UiAction =
        { ref -> UiAction.Type(Target.Ref(ref("field")), "text", append = append) }

    /**
     * Where one action makes a call to the device after another, each stopped in the one before:
     * the call after it is not made.
     */
    private val following =
        listOf(
            Kind("ENTER the field does not take: stopped in its action", Stop(setOf(At.NODE)), {
                host.ime = ime
                refuses += AccessibilityAction.ACTION_IME_ENTER.id
            }) { UiAction.Key(SystemKey.ENTER) },
            Kind("tap at a point the system refuses: stopped in the gesture", Stop(setOf(At.GESTURE)), {
                host.gestureAnswer = GestureAnswer.REFUSED
            }) { UiAction.Tap(Target.Point(500, 300)) },
            Kind("long press by ref the system refuses: stopped in the gesture", Stop(setOf(At.GESTURE)), {
                host.gestureAnswer = GestureAnswer.REFUSED
            }) { ref -> UiAction.Tap(Target.Ref(ref("go")), long = true) },
            Kind("tap by ref the app refuses: stopped in the click", Stop(setOf(At.NODE)), {
                refuses += AccessibilityNodeInfo.ACTION_CLICK
            }) { ref -> UiAction.Tap(Target.Ref(ref("go"))) },
            Kind("scroll by ref the list does not take: stopped in its action", Stop(setOf(At.NODE)), {
                refuses += AccessibilityAction.ACTION_SCROLL_DOWN.id
            }) { ref -> UiAction.Scroll(Target.Ref(ref("list")), Direction.DOWN) },
            Kind(
                "type by ref through the keyboard's connection: stopped in the refused SET_TEXT",
                Stop(setOf(At.NODE)),
                { refusesTyping(keyboard = true) },
                typing(),
            ),
            Kind(
                "type by ref into an unfocused field through the keyboard: stopped in the refused SET_TEXT",
                Stop(setOf(At.NODE)),
                {
                    refusesTyping(keyboard = true)
                    field.isFocused = false
                },
                typing(),
            ),
            Kind(
                "append by ref through the keyboard's connection that does not move the cursor: stopped in it",
                Stop(setOf(At.IME)),
                { refusesTyping(keyboard = true) },
                typing(append = true),
            ),
            Kind(
                "append by ref through the keyboard's connection: stopped in moving the cursor",
                Stop(setOf(At.IME)),
                {
                    refusesTyping(keyboard = true)
                    imeMovesCursor = true
                    imeSelection = DRAFT_END to DRAFT_END
                },
                typing(append = true),
            ),
            Kind(
                "type by ref into a password through the keyboard's connection: stopped in selecting it all",
                Stop(setOf(At.IME)),
                {
                    refusesTyping(keyboard = true)
                    field.isPassword = true
                },
                typing(),
            ),
            Kind(
                "type by ref through the keyboard's connection: stopped in looking it up",
                Stop(setOf(At.KEYBOARD)),
                { refusesTyping(keyboard = true) },
                typing(),
            ),
            // The read after the refused SET_TEXT, then the selection read back.
            Kind("type by ref by pasting: stopped in reading the selection back", Stop(setOf(At.REFRESH), 2), {
                refusesTyping(keyboard = false)
            }, typing()),
            Kind("type by ref by pasting: stopped in the refused SET_TEXT", Stop(setOf(At.NODE)), {
                refusesTyping(keyboard = false)
            }, typing()),
            // What the paste puts back is read after the levels before it reached the device.
            Kind("type by ref by pasting: stopped in reading the clipboard", Stop(setOf(At.CLIPBOARD)), {
                refusesTyping(keyboard = false)
            }, typing()),
            // SET_TEXT, then the selection of the field's text.
            Kind("type by ref by pasting: stopped in selecting the old text", Stop(setOf(At.NODE), 2), {
                refusesTyping(keyboard = false)
            }, typing()),
            Kind("type by ref by pasting: stopped in putting the text on the clipboard", Stop(setOf(At.CLIP)), {
                refusesTyping(keyboard = false)
            }, typing()),
        )

    /** Typing with submit, by ref or without a target, its ENTER taken by the field or [keyboard]'s. */
    private fun submitting(
        name: String,
        stop: Stop,
        keyboard: Boolean = false,
    ): List<Kind> =
        listOf(
            Kind("$name: by ref", stop, { submitted(keyboard) }) { ref ->
                UiAction.Type(Target.Ref(ref("field")), "text", submit = true)
            },
            Kind("$name: without a target", stop, { submitted(keyboard) }) {
                UiAction.Type(null, "text", submit = true)
            },
        )

    private val kinds =
        listOf(
            Kind("BACK") { UiAction.Key(SystemKey.BACK) },
            Kind("HOME") { UiAction.Key(SystemKey.HOME) },
            Kind("ENTER") { UiAction.Key(SystemKey.ENTER) },
            Kind("ENTER through the keyboard's connection", Stop(setOf(At.KEYBOARD)), {
                host.ime = ime
                refuses += AccessibilityAction.ACTION_IME_ENTER.id
            }) { UiAction.Key(SystemKey.ENTER) },
            Kind("tap at a point") { UiAction.Tap(Target.Point(500, 300)) },
            // Stopped in the look again before the helper makes it, past the look before the system's.
            Kind("tap at a point the system refuses", Stop(looks, 2), { host.gestureAnswer = GestureAnswer.REFUSED }) {
                UiAction.Tap(Target.Point(500, 300))
            },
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
        ) +
            submitting("type and submit stopped in the typing", Stop(setOf(At.NODE))) +
            // The field read back once typed, then again just before its ENTER.
            submitting("type and submit stopped in the read before ENTER", Stop(setOf(At.REFRESH), 2)) +
            submitting(
                "type and submit through the keyboard stopped in the typing",
                Stop(setOf(At.NODE)),
                keyboard = true,
            )

    /**
     * [kind] made on a fresh display, stopped where [kind] says: whether that came, whether the call
     * threw the cancellation, and what reached the device after the stop.
     */
    private suspend fun TestScope.stopped(kind: Kind): String {
        val device = Device().apply(kind.setup)
        val port = port(device)
        val planned = port.snapshot(SnapshotOptions())
        val action = kind.action { id -> planned.elements.single { it.resourceId == id }.ref }
        var seen = 0
        var atStop = -1
        var returned = false
        val job =
            launch {
                port.act(action, planned.id, planned.id) {
                    val owner = currentCoroutineContext().job
                    device.onEvent = { at ->
                        if (at in kind.stop.at && ++seen == kind.stop.nth) {
                            atStop = device.effects()
                            owner.cancel()
                        }
                    }
                    true
                }
                returned = true
            }
        job.join()
        device.onEvent = {}
        val after = if (atStop < 0) "no stop" else "${device.effects() - atStop}"
        return "stopped ${seen >= kind.stop.nth} threw ${job.isCancelled && !returned} done after the stop $after"
    }

    @Test
    fun aStopAfterTheCheckLeavesTheDeviceUntouchedFromThen() =
        runTest(timeout = 90.seconds) {
            val cells = LinkedHashMap<String, String>()
            for (kind in kinds + following) cells[kind.name] = stopped(kind)

            assertEquals(cells.mapValues { "stopped true threw true done after the stop 0" }, cells)
        }

    @Test
    fun typingWithSubmitThatIsNotStoppedIsSubmitted() =
        runTest(timeout = 60.seconds) {
            val cells = LinkedHashMap<String, String>()
            for (keyboard in listOf(false, true)) {
                for (kind in submitting("type and submit with the keyboard $keyboard", Stop(emptySet()), keyboard)) {
                    val device = Device().apply(kind.setup)
                    val port = port(device)
                    val planned = port.snapshot(SnapshotOptions())
                    val action = kind.action { id -> planned.elements.single { it.resourceId == id }.ref }
                    val outcome = port.act(action, planned.id, planned.id) { true }
                    cells[kind.name] = "${outcome.status} field ${device.field.log.ids} keyboard ${device.imeCalls}"
                }
            }

            val typed = AccessibilityNodeInfo.ACTION_SET_TEXT
            val enter = AccessibilityAction.ACTION_IME_ENTER.id
            assertEquals(
                cells.mapValues { (cell, _) ->
                    val keyboard = if (cell.contains("keyboard true")) "[editor action]" else "[]"
                    "${ActionOutcome.Status.Ok} field [$typed, $enter] keyboard $keyboard"
                },
                cells,
            )
        }
}

/** What the port asks, and what reaches the device: where a stop may land. */
private enum class At {
    /** The display's windows. */
    WINDOWS,

    /** How the display takes and samples touches. */
    DISPLAY,

    /** The keyboard's connection, looked up. */
    KEYBOARD,

    /** A node read again. */
    REFRESH,

    /** An action on a node. */
    NODE,

    /** A call through the keyboard's connection that edits the field or acts on it. */
    IME,

    /** The user's clip, read so that it can be put back after a paste. */
    CLIPBOARD,

    /** A text put on the clipboard. */
    CLIP,

    /** A gesture the system is given. */
    GESTURE,
}

/** Where the cursor is at the end of the field's own text, "draft". */
private const val DRAFT_END = 5

/** The queries before a touch or ENTER: where a stop lands unless a kind says otherwise. */
private val looks = setOf(At.WINDOWS, At.DISPLAY, At.KEYBOARD)
