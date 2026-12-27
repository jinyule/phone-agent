package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.os.Bundle
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.util.ReflectionHelpers

/** Display used by the fixtures: 1000×2000 px, so pixel ↔ normalized maths stays readable. */
internal val GEOMETRY = DisplayGeometry(1000, 2000)

internal const val APP = "com.example.app"
internal const val OWN = "dev.phoneagent"

/**
 * Actions performed on a fixture node and on every copy of it. Robolectric hands out copies from
 * `getChild`, `getParent` and `AccessibilityWindowInfo.getRoot`; copies share the action listener,
 * which is this log, so it sees actions on all of them.
 */
internal class NodeLog : ShadowAccessibilityNodeInfo.OnPerformActionListener {
    val actions = ArrayList<Pair<Int, Bundle?>>()

    /** Decides each action's result; accepts everything by default. */
    var answer: (action: Int, args: Bundle?) -> Boolean = { _, _ -> true }

    val ids: List<Int> get() = actions.map { it.first }

    override fun onPerformAccessibilityAction(
        action: Int,
        arguments: Bundle?,
    ): Boolean {
        actions += action to arguments
        return answer(action, arguments)
    }
}

/**
 * The action log of a node made by [node], or of a copy of one. It is held by the node's shadow
 * alone: nothing outside the node keeps it, so a test's nodes are freed when the test drops them
 * (a suite of thousands of tests runs in one JVM). Robolectric gives no getter for the listener.
 * Fails for any other node, which has no log.
 */
internal val AccessibilityNodeInfo.log: NodeLog
    get() =
        ReflectionHelpers.getField<Any?>(shadowOf(this), "actionListener") as? NodeLog
            ?: error("not a node made by node(): $this")

/**
 * A visible, enabled node of [className] at [bounds] (pixels) in [pkg], configured by [setup].
 * It equals its copies and no other node, as the nodes of one view do on a device: Robolectric
 * gives a node the id it compares nodes by only when the node is first copied, and gives that
 * first copy none, so one copy is made and dropped here.
 */
internal fun node(
    className: String,
    bounds: Rect,
    pkg: String = APP,
    setup: AccessibilityNodeInfo.() -> Unit = {},
): AccessibilityNodeInfo {
    val node = AccessibilityNodeInfo()
    @Suppress("DEPRECATION") // The copy Robolectric shadows; the copy constructor does not set the id.
    AccessibilityNodeInfo.obtain(node)
    shadowOf(node).setOnPerformActionListener(NodeLog())
    node.className = className
    node.packageName = pkg
    node.setBoundsInScreen(bounds)
    node.isVisibleToUser = true
    node.isEnabled = true
    node.setup()
    return node
}

/** Adds [children] under this node (Robolectric keeps parent links). */
internal fun AccessibilityNodeInfo.with(vararg children: AccessibilityNodeInfo): AccessibilityNodeInfo {
    children.forEach { shadowOf(this).addChild(it) }
    return this
}

/** A full-display window of [type] with [root], id [id] and z-order [layer] on [displayId]. */
internal fun window(
    root: AccessibilityNodeInfo?,
    id: Int = 1,
    layer: Int = 0,
    type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
    displayId: Int = 0,
): AccessibilityWindowInfo {
    val window = AccessibilityWindowInfo()
    val shadow = shadowOf(window)
    shadow.setRoot(root)
    shadow.setId(id)
    shadow.setLayer(layer)
    shadow.setType(type)
    shadow.setBoundsInScreen(GEOMETRY.pixels)
    shadow.setDisplayId(displayId)
    return window
}

/** Records what the screen port asks of the accessibility service. */
internal class FakeHost(
    var windows: Map<Int, List<AccessibilityWindowInfo>> = emptyMap(),
    var sizes: Map<Int, Size> = mapOf(0 to Size(GEOMETRY.width, GEOMETRY.height)),
) : ScreenHost {
    val flow = MutableSharedFlow<A11yEvent>(extraBufferCapacity = 64)
    val gestures = ArrayList<Pair<Int, List<Stroke>>>()
    val globalActions = ArrayList<Int>()

    /**
     * Its own, not the process's: a gesture a test stopped waiting for stays in flight until its
     * limit, and would keep another test's main-display card closed.
     */
    override var gestureFlights: GestureFlights = GestureFlights()

    /** How the system answers a gesture, after [gestureAnswerMs]. */
    var gestureAnswer = GestureAnswer.COMPLETED

    var acceptGlobal = true
    var shot: Screenshot = Screenshot.Failed(0)

    /** How a screenshot is answered; by default at once with [shot]. */
    var takeShot: suspend () -> Screenshot = { shot }

    /** Windows captured alone, in order. */
    val windowShots = ArrayList<Int>()

    /** How a window screenshot is answered; by default as before API 34 (no such call). */
    var takeWindowShot: suspend (Int) -> Screenshot? = { null }
    var windowStates: List<A11yEvent> = emptyList()

    /** The window-state changes of each display listed here, newest first; others get [windowStates]. */
    var windowStatesOn: Map<Int, List<A11yEvent>> = emptyMap()
    var ime: ImeConnection? = null

    /** Called after every gesture, e.g. to change the tree as the app would. */
    var onGesture: () -> Unit = {}

    /** How long a gesture takes to be answered, after [onGesture]. */
    var gestureAnswerMs: Long = 0

    /** Called each time [events] is read, before it is returned. */
    var onEvents: () -> Unit = {}

    override val events: Flow<A11yEvent> get() = flow.also { onEvents() }

    /** Called each time [windowsOn] is asked, before it answers, e.g. to change the windows just then. */
    var onWindows: () -> Unit = {}

    override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
        onWindows()
        return windows[displayId].orEmpty()
    }

    override fun displaySize(displayId: Int): Size? = sizes[displayId]

    override fun recentWindowStates(displayId: Int): List<A11yEvent> = windowStatesOn[displayId] ?: windowStates

    override val userTaps: UserTaps = UserTaps(OWN)

    override suspend fun dispatchStrokes(
        displayId: Int,
        strokes: List<Stroke>,
    ): GestureAnswer {
        gestures += displayId to strokes
        onGesture()
        delay(gestureAnswerMs)
        return gestureAnswer
    }

    override fun performGlobalAction(action: Int): Boolean {
        globalActions += action
        return acceptGlobal
    }

    override suspend fun screenshot(displayId: Int): Screenshot = takeShot()

    /**
     * How a probe window is shown; by default as a window of this service added to [windows] on
     * the display, removed again on close.
     */
    var showWindow: (Int) -> ProbeOverlay = { displayId ->
        val overlay = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        val shown =
            window(node("android.view.View", Rect(0, 0, 1, 1), OWN), id = 999, type = overlay, displayId = displayId)
        windows = windows + (displayId to windows[displayId].orEmpty() + shown)
        ProbeOverlay.Shown { windows = windows + (displayId to windows[displayId].orEmpty() - shown) }
    }

    override suspend fun showProbeWindow(displayId: Int): ProbeOverlay = showWindow(displayId)

    override suspend fun windowScreenshot(windowId: Int): Screenshot? {
        windowShots += windowId
        return takeWindowShot(windowId)
    }

    var imeRequests: Int = 0
        private set

    override fun imeConnection(): ImeConnection? {
        imeRequests++
        return ime
    }
}
