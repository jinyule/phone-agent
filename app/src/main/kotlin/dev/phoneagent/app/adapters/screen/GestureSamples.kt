package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TouchSurface
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * How often the system sends the moves of an accessibility gesture on the main display, as far
 * as one port has seen ([ScreenHost.gestureSampleMs]): the slowest since the port was made. Each
 * read of the display and each check before a swipe ([slowerThan]) counts, and each snapshot of
 * the display says it ([TouchSurface.gestureSampleMs]), so the policy judges a swipe's long press
 * a sample earlier. The slowest rather than the latest: a display whose refresh rate drops now
 * and then would otherwise have most swipes stopped by [slowerThan] and the screen read again,
 * maybe again and again. The cost: once a slow sample has been seen, swipes on the main display
 * may ask more, as long as the port lasts. On a background display ([main] false) nothing is kept
 * or said: the helper sends the moves the policy reads.
 */
internal class GestureSamples(
    private val main: Boolean,
) {
    private val slowest = AtomicInteger()

    /** [geometry] as [stamped], once what [host] says about [displayId] now counts. */
    fun sampled(
        host: ScreenHost,
        displayId: Int,
        geometry: DisplayGeometry,
    ): DisplayGeometry {
        if (main) host.gestureSampleMs(displayId)?.let(::seen)
        return stamped(geometry)
    }

    /**
     * [geometry], its touch saying the slowest sample seen ([TouchSurface.gestureSampleMs]); as it
     * is on a background display, without a touch, or before any sample was seen.
     */
    fun stamped(geometry: DisplayGeometry): DisplayGeometry {
        val touch = geometry.touch
        val sampleMs = slowest.get()
        return if (main && touch != null && sampleMs > 0) {
            DisplayGeometry(geometry.width, geometry.height, touch.copy(gestureSampleMs = sampleMs))
        } else {
            geometry
        }
    }

    /**
     * The main display now samples a gesture more slowly than [planned] says it did, than
     * [PressRules.DEFAULT_GESTURE_FRAME_MS] when it says nothing: the policy judged a swipe there a
     * sample too late, and it is not made. What [host] says about [displayId] now counts. Checked
     * just before the gesture is sent; the system works its sample out again when it sends it, so
     * a rate that drops between the two is not caught. `false` on a background display and when
     * the host does not say.
     */
    fun slowerThan(
        planned: ScreenSnapshot?,
        host: ScreenHost,
        displayId: Int,
    ): Boolean {
        val now = if (main) host.gestureSampleMs(displayId) else null
        now?.let(::seen)
        return now != null && now > (planned?.touch?.gestureSampleMs ?: PressRules.DEFAULT_GESTURE_FRAME_MS)
    }

    private fun seen(sampleMs: Int) {
        slowest.accumulateAndGet(sampleMs) { a, b -> max(a, b) }
    }
}
