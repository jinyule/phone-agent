package dev.phoneagent.app.adapters.screen

import android.graphics.Bitmap
import android.util.Size
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.TouchSurface
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What [AndroidScreen] needs from the accessibility service. The service implements it; tests use a
 * fake. One instance lives as long as one service connection: after a reconnect the old instance's
 * [events] stay silent and every call should go through the new instance.
 *
 * Threading: [windowsOn], [displaySize] and the node calls made on the returned trees are blocking
 * binder calls; callers run them off the main thread.
 */
internal interface ScreenHost {
    /**
     * Where each gesture sent through this host ([dispatchStrokes]) counts as in flight: the
     * process's ([processGestureFlights]).
     */
    val gestureFlights: GestureFlights get() = processGestureFlights

    /** Windows currently on [displayId] in no particular order; empty when the display has none or does not exist. */
    fun windowsOn(displayId: Int): List<AccessibilityWindowInfo>

    /** Size of [displayId] in pixels in its current rotation, or `null` when the display does not exist. */
    fun displaySize(displayId: Int): Size?

    /**
     * How [displayId], [size] in pixels ([displaySize]), takes touches: the touch slop its views
     * read and the long-press time, estimated where the system gives none (the service's host
     * logs which). Fails with `ScreenUnavailableException` when the display is not there any more.
     * `null` when this host cannot say (a test's); then the policy judges swipes on it by its own
     * bounds. A blocking call like [displaySize].
     */
    fun touchOf(
        displayId: Int,
        size: Size,
    ): TouchSurface? = null

    /**
     * How often the system sends a move of an accessibility gesture on [displayId] now, in
     * milliseconds, as `AccessibilityService.dispatchGesture` works it out: on a display whose
     * refresh rate changes (a variable-rate one), this changes too. `null` when this host cannot
     * say (a test's). A blocking call like [displaySize].
     */
    fun gestureSampleMs(displayId: Int): Int? = null

    /** Accessibility events of this connection, already copied out of the recycled system objects. */
    val events: Flow<A11yEvent>

    /** The most recent window-state changes on [displayId], newest first (activity tracking). */
    fun recentWindowStates(displayId: Int): List<A11yEvent>

    /**
     * The user's taps on the main display, kept from this connection's events while a watch asks
     * for them ([UserTaps.recordUntil]).
     */
    val userTaps: UserTaps

    /**
     * Dispatches one gesture made of [strokes] on [displayId] and waits for the system's answer. A
     * caller that stops waiting (a timeout) does not cancel a gesture the system took: it goes on,
     * and its answer is dropped.
     */
    suspend fun dispatchStrokes(
        displayId: Int,
        strokes: List<Stroke>,
    ): GestureAnswer

    /** `AccessibilityService.performGlobalAction`; acts on the focused display. */
    fun performGlobalAction(action: Int): Boolean

    /**
     * Captures [displayId]. Ends with [Screenshot.Failed] when the host closes meanwhile; throws
     * `ScreenUnavailableException` when the connection is gone. The caller bounds the wait; a
     * screenshot nobody waits for any more is freed.
     */
    suspend fun screenshot(displayId: Int): Screenshot

    /**
     * Captures window [windowId] alone, the only reliable FLAG_SECURE signal: a window holding
     * secure content ends with [Screenshot.Secure]. `null` before API 34, which has no such call.
     * Ends and throws as [screenshot] does.
     */
    suspend fun windowScreenshot(windowId: Int): Screenshot?

    /** The service's own input connection to the focused editor (API 33+), or `null` when there is none. */
    fun imeConnection(): ImeConnection?

    /**
     * Shows a 1x1 transparent window of the service that takes no focus on [displayId], for the
     * capability probe to look for among [windowsOn] (the service must see windows on a display it
     * did not create); it takes touches, as accessibility reports only windows that do. Closing
     * [ProbeOverlay.Shown] removes it. Never on the main display. [ProbeOverlay.Refused], nothing
     * shown, when the display is the main one or unknown, or the system refused the window; never
     * throws but for cancellation, and a window shown after the caller was cancelled is removed
     * again.
     */
    suspend fun showProbeWindow(displayId: Int): ProbeOverlay
}

/** How the system answered a gesture ([ScreenHost.dispatchStrokes]). */
internal enum class GestureAnswer {
    /** It reports the gesture completed. */
    COMPLETED,

    /** It did not take the gesture (`dispatchGesture` answered `false`): nothing was sent. */
    REFUSED,

    /**
     * It took the gesture, then reports it cancelled: what was sent before, the touch going down
     * included, may have reached the app. A gesture the system took but never started is answered
     * so too; the two are not told apart.
     */
    CANCELLED,
}

/** What [ScreenHost.showProbeWindow] did. */
internal sealed interface ProbeOverlay {
    /** The window is on the display; [close] removes it. */
    fun interface Shown :
        ProbeOverlay,
        AutoCloseable

    /** Nothing was shown, because of [reason] (English, for the probe's detail). */
    data class Refused(
        val reason: String,
    ) : ProbeOverlay
}

/**
 * An accessibility event reduced to the fields the screen port uses.
 *
 * @property displayId display the event happened on.
 * @property type `AccessibilityEvent.TYPE_*`.
 * @property packageName source package, or `null`.
 * @property className source class (an activity for window-state changes), or `null`.
 * @property windowId window the event came from, or -1 when it has none.
 * @property at when the event happened (`AccessibilityEvent.getEventTime`, the
 *   `SystemClock.uptimeMillis` clock), 0 when not told.
 */
internal data class A11yEvent(
    val displayId: Int,
    val type: Int,
    val packageName: String?,
    val className: String?,
    val windowId: Int = NO_WINDOW,
    val at: Long = 0,
) {
    internal companion object {
        /** [windowId] of an event without a window (`AccessibilityWindowInfo.UNDEFINED_WINDOW_ID`). */
        const val NO_WINDOW: Int = -1
    }
}

/**
 * One finger of a gesture in display pixels.
 *
 * @property points path the finger follows; one point is a press in place.
 * @property startMs offset from the gesture start.
 * @property durationMs how long the finger is down, > 0.
 */
internal class Stroke(
    val points: List<PixelPoint>,
    val startMs: Long,
    val durationMs: Long,
) {
    init {
        require(points.isNotEmpty()) { "A stroke needs at least one point" }
        require(startMs >= 0 && durationMs > 0) { "Invalid stroke timing start=$startMs duration=$durationMs" }
    }
}

/** A point in display pixels. */
internal data class PixelPoint(
    val x: Float,
    val y: Float,
)

/** Result of [ScreenHost.screenshot]. */
internal sealed interface Screenshot {
    /** A software bitmap the caller owns and must recycle. */
    class Captured(
        val bitmap: Bitmap,
    ) : Screenshot

    /** A FLAG_SECURE window is on the display. */
    data object Secure : Screenshot

    /** The system refused; [code] is `AccessibilityService.ERROR_TAKE_SCREENSHOT_*`. */
    data class Failed(
        val code: Int,
    ) : Screenshot
}

/** Frees what this screenshot holds (the bitmap of [Screenshot.Captured]). */
internal fun Screenshot.release() {
    if (this is Screenshot.Captured) bitmap.recycle()
}

/**
 * The screenshot [take] gives within [waitMs], or `null` when none came in time (or [take] gave
 * none). A screenshot taken but not handed over, because the time ran out or the caller was
 * cancelled just as it came, is nobody's: it is freed here with [release], once. One that is
 * handed over is the caller's.
 */
internal suspend fun screenshotWithin(
    waitMs: Long,
    release: (Screenshot) -> Unit = Screenshot::release,
    take: suspend () -> Screenshot?,
): Screenshot? {
    var taken: Screenshot? = null
    var handedOver = false
    try {
        val shot = withTimeoutOrNull(waitMs) { take().also { taken = it } }
        handedOver = shot != null
        return shot
    } finally {
        if (!handedOver) taken?.let(release)
    }
}

/** The accessibility service's input connection to the focused editor. */
internal interface ImeConnection {
    /** Package of the editor the connection is bound to, or `null` when unknown. */
    val editorPackage: String?

    /** Commits [text], replacing the editor's content first when [replace]. Returns whether it was sent. */
    fun commit(
        text: String,
        replace: Boolean,
    ): Boolean

    /**
     * Sends the editor's IME action (search, send, done…). Returns whether it was sent, not whether
     * the editor acted on it: the input connection does not tell, so a "done" ENTER is judged only
     * by its effect on the screen.
     */
    fun performEditorAction(): Boolean

    /** Asks the editor to select [start]..[end] (a cursor when equal). Returns whether it was sent. */
    fun setSelection(
        start: Int,
        end: Int,
    ): Boolean

    /** The editor's selection as absolute offsets (start to end), or `null` when it cannot be read. */
    fun selection(): Pair<Int, Int>?

    /**
     * Whether the editor's cursor is collapsed at the end of its text (nothing follows it), or
     * `null` when that cannot be read. Works for password fields, whose text accessibility hides;
     * the text looked at is not kept.
     */
    fun cursorAtEnd(): Boolean?

    /**
     * Selects all of the editor's text and reports whether the editor confirms that the selection
     * starts at the start of its text and tells no text after it, or `null` when that cannot be read
     * (the offset of what the editor tells unknown included). An editor may tell less than it holds
     * after the selection, as the platform allows, so `true` holds for the start only: type over the
     * selection with [commitThroughEnd]. Works for password fields; the text looked at is not kept.
     */
    fun selectAll(): Boolean?

    /**
     * Commits [text] over the selection, then deletes what follows the cursor, so that after
     * [selectAll] confirmed the selection's start the editor holds just [text], whatever it told of
     * the text after the selection. Returns whether it was sent: both go over one connection, in
     * order, or neither when none is bound. The editor reports nothing more, so one that both tells
     * less than it holds and ignores the delete is not told apart.
     */
    fun commitThroughEnd(text: String): Boolean
}
