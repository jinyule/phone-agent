package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.PressRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Thresholds are checked when the configuration is built (policy-rules.md §8), and every one of
 * them is named for the run's record (`policy/rules`).
 */
class PolicyTuningTest {
    private val lengths: Map<String, (Int) -> PolicyTuning> =
        mapOf(
            "labelMax" to { v -> PolicyTuning(labelMax = v) },
            "contextMax" to { v -> PolicyTuning(contextMax = v) },
            "shortText" to { v -> PolicyTuning(shortText = v) },
            "totalTextMax" to { v -> PolicyTuning(totalTextMax = v) },
            "labelRead" to { v -> PolicyTuning(labelRead = v) },
        )

    private val limits: Map<String, (Int) -> PolicyTuning> =
        mapOf(
            "maxElements" to { v -> PolicyTuning(maxElements = v) },
            "maxScreenText" to { v -> PolicyTuning(maxScreenText = v) },
            "maxDepth" to { v -> PolicyTuning(maxDepth = v) },
            "totalsRead" to { v -> PolicyTuning(totalsRead = v) },
        )

    private val distances: Map<String, (Int) -> PolicyTuning> =
        mapOf(
            "titleBand" to { v -> PolicyTuning(titleBand = v) },
            "clearNear" to { v -> PolicyTuning(clearNear = v) },
            "rowSwipeMin" to { v -> PolicyTuning(rowSwipeMin = v) },
            "rowMinWidth" to { v -> PolicyTuning(rowMinWidth = v) },
            "carouselMax" to { v -> PolicyTuning(carouselMax = v) },
            "pressSlop" to { v -> PolicyTuning(pressSlop = v) },
        )

    private val durations: Map<String, (Int) -> PolicyTuning> =
        mapOf(
            "longPressMs" to { v -> PolicyTuning(longPressMs = v, longPressMarginMs = 0, gestureFrameMs = 0) },
        )

    @Test
    fun `the rules version records the rule set the evals were judged against`() {
        // 9: taps at a point, and typing or scrolling without a ref, on another screen than the
        // current one are stale; links are refused as phone_launch refuses them; a swipe that
        // presses where it starts is judged as that press. A change that can alter a verdict bumps
        // this and updates the expected value here; one that does not bump it is stopped in review.
        assertEquals(9, PolicyTuning.RULES_VERSION)
    }

    @Test
    fun `the defaults are valid`() {
        assertEquals(12, PolicyTuning().labelMax)
        assertEquals(100, PolicyTuning().rowSwipeMin)
        assertEquals(
            listOf(120, 5_000, 100_000, 100, 8),
            PolicyTuning().let {
                listOf(it.labelRead, it.maxElements, it.maxScreenText, it.maxDepth, it.totalsRead)
            },
        )
        assertEquals(PressRules(), PolicyTuning().press)
    }

    @Test
    fun `the press rules are the slop, long-press time, margin and frame configured`() {
        assertEquals(
            PressRules(slop = 30, longPressMs = 500, longPressMarginMs = 50, gestureFrameMs = 17),
            PolicyTuning(pressSlop = 30, longPressMs = 500, longPressMarginMs = 50, gestureFrameMs = 17).press,
        )
    }

    @Test
    fun `the long-press margin is shorter than the long-press time, and may be none`() {
        val errors =
            listOf(-1, 400).map { v ->
                assertThrows<IllegalArgumentException>("$v") { PolicyTuning(longPressMarginMs = v) }.message
            }
        assertEquals(
            listOf(
                "PolicyTuning.longPressMarginMs must be in 0..399, got -1",
                "PolicyTuning.longPressMarginMs must be in 0..399, got 400",
            ),
            errors,
        )
        assertEquals(0, PolicyTuning(longPressMarginMs = 0).longPressMarginMs)
        assertEquals(399, PolicyTuning(longPressMarginMs = 399, gestureFrameMs = 0).longPressMarginMs)
        assertEquals(
            499,
            PolicyTuning(longPressMs = 500, longPressMarginMs = 499, gestureFrameMs = 0).longPressMarginMs,
        )
    }

    @Test
    fun `the main display's frame is shorter than the long-press time less the margin, and may be none`() {
        val errors =
            listOf(-1, 300).map { v ->
                assertThrows<IllegalArgumentException>("$v") { PolicyTuning(gestureFrameMs = v) }.message
            }
        val held = assertThrows<IllegalArgumentException> { PolicyTuning(longPressMarginMs = 366) }.message
        assertEquals(
            listOf(
                "PolicyTuning.gestureFrameMs must be in 0..299, got -1",
                "PolicyTuning.gestureFrameMs must be in 0..299, got 300",
                "PolicyTuning.gestureFrameMs must be in 0..33, got 34",
            ),
            errors + held,
        )
        assertEquals(34, PolicyTuning().gestureFrameMs)
        assertEquals(0, PolicyTuning(gestureFrameMs = 0).gestureFrameMs)
        assertEquals(299, PolicyTuning(gestureFrameMs = 299).gestureFrameMs)
        assertEquals(365, PolicyTuning(longPressMarginMs = 365).longPressMarginMs)
    }

    @Test
    fun `a touch on a screen that does not say its display is judged 4 cells either way, at most 16`() {
        val errors =
            listOf(-1, 17).map { v ->
                assertThrows<IllegalArgumentException>("$v") { PolicyTuning(unknownReachCells = v) }.message
            }
        assertEquals(
            listOf(
                "PolicyTuning.unknownReachCells must be in 0..16, got -1",
                "PolicyTuning.unknownReachCells must be in 0..16, got 17",
            ),
            errors,
        )
        assertEquals(
            listOf(4, 0, 16),
            listOf(PolicyTuning(), PolicyTuning(unknownReachCells = 0), PolicyTuning(unknownReachCells = 16)).map {
                it.unknownReachCells
            },
        )
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = [0, -1, 1001])
    fun `a length outside 1 to 1000 fails, naming the field`(value: Int) {
        for ((name, build) in lengths) {
            val error = assertThrows<IllegalArgumentException>(name) { build(value) }
            assertEquals("PolicyTuning.$name must be in 1..1000, got $value", error.message)
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = [-1, 1000])
    fun `a distance outside the screen coordinates fails, naming the field`(value: Int) {
        for ((name, build) in distances) {
            val error = assertThrows<IllegalArgumentException>(name) { build(value) }
            assertEquals("PolicyTuning.$name must be in 0..999, got $value", error.message)
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = [0, -1, 10_000_001])
    fun `a limit outside 1 to 10000000 fails, naming the field`(value: Int) {
        for ((name, build) in limits) {
            val error = assertThrows<IllegalArgumentException>(name) { build(value) }
            assertEquals("PolicyTuning.$name must be in 1..10000000, got $value", error.message)
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = [0, -1, 10_001])
    fun `a duration outside 1 to 10000 ms fails, naming the field`(value: Int) {
        for ((name, build) in durations) {
            val error = assertThrows<IllegalArgumentException>(name) { build(value) }
            assertEquals("PolicyTuning.$name must be in 1..10000, got $value", error.message)
        }
    }

    @Test
    fun `the ends of each range are valid`() {
        for (build in lengths.values) {
            build(1)
            build(1000)
        }
        for (build in limits.values) {
            build(1)
            build(10_000_000)
        }
        for (build in distances.values) {
            build(0)
            build(999)
        }
        for (build in durations.values) {
            build(1)
            build(10_000)
        }
    }

    /** A valid value of every field, none of them its default. */
    private val changed =
        PolicyTuning(
            labelMax = 13,
            contextMax = 41,
            shortText = 21,
            totalTextMax = 31,
            labelRead = 121,
            titleBand = 151,
            clearNear = 81,
            rowSwipeMin = 101,
            rowMinWidth = 601,
            carouselMax = 401,
            pressSlop = 25,
            maxElements = 5_001,
            maxScreenText = 100_001,
            maxDepth = 101,
            totalsRead = 9,
            longPressMs = 401,
            longPressMarginMs = 101,
            gestureFrameMs = 35,
            unknownReachCells = 5,
        )

    @Test
    fun `every field is named with its value, in declaration order`() {
        assertEquals(
            mapOf(
                "labelMax" to 13,
                "contextMax" to 41,
                "shortText" to 21,
                "totalTextMax" to 31,
                "labelRead" to 121,
                "titleBand" to 151,
                "clearNear" to 81,
                "rowSwipeMin" to 101,
                "rowMinWidth" to 601,
                "carouselMax" to 401,
                "pressSlop" to 25,
                "maxElements" to 5_001,
                "maxScreenText" to 100_001,
                "maxDepth" to 101,
                "totalsRead" to 9,
                "longPressMs" to 401,
                "longPressMarginMs" to 101,
                "gestureFrameMs" to 35,
                "unknownReachCells" to 5,
            ).toList(),
            changed.byName().toList(),
        )
        // A field added to the class but not to the record would make the record incomplete: the
        // data class's own text lists every field in declaration order.
        val declared = Regex("""(\w+)=""").findAll(changed.toString()).map { it.groupValues[1] }.toList()
        assertEquals(declared, changed.byName().keys.toList())
        assertEquals(
            lengths.keys + distances.keys + limits.keys + durations.keys + "longPressMarginMs" + "gestureFrameMs" +
                "unknownReachCells",
            PolicyTuning().byName().keys,
        )
    }
}
