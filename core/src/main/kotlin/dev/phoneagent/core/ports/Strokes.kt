package dev.phoneagent.core.ports

/**
 * When the touch of a stroke is sent: the down at 0, then one point every [FRAME_MS] along its
 * path until the up at its duration, at least one per segment and at most [MAX_POINTS] in all.
 * Point `i` of [steps] lies `i / steps` of the way along the path and is sent at [timeOf]. The
 * points between the down and the up are moves; the up is sent where the path ends, with no
 * move there first.
 *
 * One schedule for everyone who needs it: the app injects strokes by it, and [PressRules] judges
 * a swipe by the moves it sends.
 */
public object Strokes {
    /** Time between two points of a moving stroke, about one frame. */
    public const val FRAME_MS: Long = 16

    /** Most points one stroke may carry, the down and the up included (the helper's limit). */
    public const val MAX_POINTS: Int = 1_024

    /**
     * How many steps a moving stroke of [segments] segments (at least one) lasting [durationMs]
     * (more than 0) takes: one point after the down per step, the last one the up. Fails with
     * [IllegalArgumentException] for a stroke that does not move or does not last.
     */
    public fun steps(
        durationMs: Long,
        segments: Int,
    ): Int {
        require(segments in 1 until MAX_POINTS) { "A moving stroke has 1..${MAX_POINTS - 1} segments, got $segments" }
        require(durationMs > 0) { "A stroke lasts more than 0 ms, got $durationMs" }
        return (durationMs / FRAME_MS).coerceIn(segments.toLong(), MAX_POINTS - 1L).toInt()
    }

    /**
     * When point [i] (0..[steps]) of a stroke of [steps] steps lasting [durationMs] is sent, in ms
     * after the down: `durationMs · i / steps` rounded down, without overflow for any duration.
     */
    public fun timeOf(
        i: Int,
        steps: Int,
        durationMs: Long,
    ): Long = durationMs / steps * i + durationMs % steps * i / steps
}
