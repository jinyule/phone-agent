package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityWindowInfo

/**
 * Windows found to show FLAG_SECURE content, by accessibility window id (ids are not reused while
 * a window lives). Only a capture of the window finds them ([probe]; [look], then [mark]), so a
 * window is known secure from the first frame asked of it; a later capture that gets it unmarks it.
 * ScreenObserver captures a marked window again at every read it registers, so the mark ends with
 * FLAG_SECURE even when no frame is asked for any more. Bounded:
 * the oldest marks are dropped first.
 *
 * @param waitMs longest wait for one window capture ([ScreenTimings.screenshotWaitMs]).
 */
internal class SecureWindows(
    private val waitMs: Long,
    private val keep: Int = KEPT,
) {
    private val marked = LinkedHashSet<Int>()

    /** Whether [windowId] was found secure the last time it was probed. */
    @Synchronized
    operator fun contains(windowId: Int): Boolean = windowId in marked

    /**
     * Captures the top application window of [windows] alone ([ScreenHost.windowScreenshot]) and
     * remembers what it shows. Returns whether that window is secure: as found now, or as last found
     * when the capture tells nothing (refused, timed out, before API 34).
     */
    suspend fun probe(
        host: ScreenHost,
        windows: List<AccessibilityWindowInfo>,
    ): Boolean {
        val top = ScreenReader.topApp(windows)?.first?.id ?: return false
        look(host, top)?.let { mark(top, it) }
        return top in this
    }

    /**
     * Captures window [windowId] alone and says whether it is secure: `true` when it is, `false`
     * when it was captured, `null` when the capture tells nothing (refused, timed out, before API
     * 34). Marks nothing: the caller marks with [mark], so a read that is given up (cancelled
     * here) leaves the marks as they were.
     */
    suspend fun look(
        host: ScreenHost,
        windowId: Int,
    ): Boolean? =
        when (val shot = screenshotWithin(waitMs) { host.windowScreenshot(windowId) }) {
            Screenshot.Secure -> true
            is Screenshot.Captured -> false.also { shot.release() }
            is Screenshot.Failed, null -> null
        }

    /** Remembers whether [windowId] is [secure], as [look] found it. */
    @Synchronized
    fun mark(
        windowId: Int,
        secure: Boolean,
    ) {
        marked -= windowId
        if (secure) marked += windowId
        while (marked.size > keep) marked -= marked.first()
    }

    private companion object {
        const val KEPT = 16
    }
}
