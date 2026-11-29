package dev.phoneagent.app.service

import android.os.Build

/** Android 11 samples every gesture at this interval, whatever the display. */
private const val FIXED_SAMPLE_MS = 16

/** What Android samples at for a service targeting 10 or lower, or a display that is not there. */
private const val FALLBACK_SAMPLE_MS = 100

private const val MS_PER_SECOND = 1000

/**
 * How often `AccessibilityService.dispatchGesture` sends a move of a gesture, in milliseconds, on
 * Android [sdk] for a service targeting [targetSdk], on a display whose `Display.getRefreshRate`
 * reads [refreshRate] (`null`: there is no such display), worked out as AOSP does: on 11 (API 30)
 * 16 ms, fixed; from 12 on 100 ms for a service targeting 10 or lower and without a display, else
 * `1000 / refreshRate` cut to a whole number, 100 ms when that is less than 1. A rate that reads 0
 * (14 and later read 0 for a display without modes) gives [Int.MAX_VALUE], as the cut does.
 */
internal fun gestureSampleMsOf(
    sdk: Int,
    targetSdk: Int,
    refreshRate: Float?,
): Int =
    when {
        sdk <= Build.VERSION_CODES.R -> FIXED_SAMPLE_MS
        targetSdk <= Build.VERSION_CODES.Q || refreshRate == null -> FALLBACK_SAMPLE_MS
        else -> (MS_PER_SECOND / refreshRate).toInt().let { if (it < 1) FALLBACK_SAMPLE_MS else it }
    }
