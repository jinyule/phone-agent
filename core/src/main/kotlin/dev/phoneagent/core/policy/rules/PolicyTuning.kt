package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.ScreenCoordinates
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.TouchSurface

/**
 * The heuristic thresholds of [PolicyRules] (policy-rules.md §8). Each one trades missed risks
 * against needless questions, so they are configuration with checked ranges rather than constants
 * spread over the rules. Not shown to users. Each length says what it counts: the lengths of
 * labels and texts count normalized characters (NFKC, lower case, simplified, without whitespace
 * and zero-width characters: [Text.compact]), [maxScreenText] counts characters as given, since it
 * bounds work; distances are normalized screen coordinates (0–999). The limits bound how long
 * reading one screen takes; a screen beyond them is treated as one that cannot be read.
 *
 * Construction fails with [IllegalArgumentException] naming the first value out of range.
 *
 * @property labelMax longest label in which a risk word counts, in normalized code points without
 *   its bracketed notes, amounts, counts, digits of any script and names that are no action ("支付宝").
 * @property contextMax longest dialog text whose risk word decides what a generic button ("确定")
 *   does, counted as [labelMax].
 * @property shortText longest text read as a heading or a label when recognizing a page, in
 *   normalized characters.
 * @property totalTextMax longest text that may hold a total label ("合计 ¥88.00"), in normalized
 *   characters.
 * @property labelRead risk checks read this many normalized characters of a control's label, each
 *   code point counted as in normalized form ([Text.prefix]); a longer label is never one word
 *   that exempts a control ("关闭", "清空").
 * @property titleBand page titles sit at or above this line.
 * @property clearNear a clear button may sit this far left or right of its field.
 * @property rowSwipeMin a sideways swipe at least this long on a list row may delete the row.
 * @property rowMinWidth list rows are at least this wide.
 * @property carouselMax scrollable areas lower than this are carousels: swiping them pages.
 * @property pressSlop the least slop of a swipe: one that moves no farther than the slop, on each
 *   axis, is a tap and refused; one whose moves stay within it of what it went down on is a press
 *   there ([PressRules.slop]). In screen coordinates like the other distances, not pixels. On a
 *   screen that says how its display takes touches the slop is that display's touch slop on each
 *   axis, widened for rounding, when that is more; without one it is this. Android's 8 dp touch
 *   slop is 24 px at 3× density, 22 across and 10 down on a 1080 × 2400 display.
 * @property maxElements a screen with more elements and OCR lines than this is not read: actions on
 *   it and reading it are refused, since checking it would take too long.
 * @property maxScreenText a screen with more characters of text than this (names, values, hints,
 *   resource ids and OCR lines together, as given: UTF-16 code units before any normalization) is
 *   not read.
 * @property maxDepth a screen whose tree has longer chains of parents than this, or a cycle, is not
 *   read.
 * @property totalsRead at most this many total labels ("合计", "实付" …) are read on a screen, best
 *   first; when more are shown and none of those has an amount after it, the amount is unclear.
 * @property longPressMs a swipe that presses may be a long press when it lasts this long, in
 *   milliseconds, or the display's long-press time when that is shorter ([PressRules.longPressMs]).
 * @property longPressMarginMs how much earlier than the long-press time a move must be sent to
 *   count against a long press, since a busy view takes moves late, in milliseconds; less than
 *   [longPressMs] ([PressRules.longPressMarginMs]).
 * @property gestureFrameMs on the main display, how much earlier again, since the system sends the
 *   moves of an accessibility gesture on a clock of its own: a frame at 30 Hz, in milliseconds, or
 *   the display's sample when it says that is longer; less than [longPressMs] less
 *   [longPressMarginMs] ([PressRules.gestureFrameMs]).
 * @property unknownReachCells on a screen that does not say how its display takes touches, a
 *   touch at a point is judged by what it may land on this many cells either way on each axis,
 *   since the pixel it goes down on is not known: on an axis of 240 pixels or more it goes down
 *   at most 4 cells before the point and 2 after it ([ScreenPixels.reach], which judges it on a
 *   screen that says). At most 16, a pixel on the shortest display a snapshot may say
 *   ([TouchSurface.MIN_SIDE_PX]).
 */
public data class PolicyTuning(
    val labelMax: Int = 12,
    val contextMax: Int = 40,
    val shortText: Int = 20,
    val totalTextMax: Int = 30,
    val labelRead: Int = 120,
    val titleBand: Int = 150,
    val clearNear: Int = 80,
    val rowSwipeMin: Int = 100,
    val rowMinWidth: Int = 600,
    val carouselMax: Int = 400,
    val pressSlop: Int = PressRules.DEFAULT_SLOP,
    val maxElements: Int = 5_000,
    val maxScreenText: Int = 100_000,
    val maxDepth: Int = 100,
    val totalsRead: Int = 8,
    val longPressMs: Int = PressRules.DEFAULT_LONG_PRESS_MS,
    val longPressMarginMs: Int = PressRules.DEFAULT_LONG_PRESS_MARGIN_MS,
    val gestureFrameMs: Int = PressRules.DEFAULT_GESTURE_FRAME_MS,
    val unknownReachCells: Int = 4,
) {
    init {
        for ((name, value) in lengths()) {
            require(value in 1..MAX_LENGTH) { "PolicyTuning.$name must be in 1..$MAX_LENGTH, got $value" }
        }
        for ((name, value) in limits()) {
            require(value in 1..MAX_LIMIT) { "PolicyTuning.$name must be in 1..$MAX_LIMIT, got $value" }
        }
        for ((name, value) in distances()) {
            require(ScreenCoordinates.isValid(value)) {
                "PolicyTuning.$name must be in 0..${ScreenCoordinates.MAX}, got $value"
            }
        }
        for ((name, value) in durations()) {
            require(value in 1..MAX_DURATION_MS) { "PolicyTuning.$name must be in 1..$MAX_DURATION_MS, got $value" }
        }
        require(longPressMarginMs in 0 until longPressMs) {
            "PolicyTuning.longPressMarginMs must be in 0..${longPressMs - 1}, got $longPressMarginMs"
        }
        require(gestureFrameMs in 0 until longPressMs - longPressMarginMs) {
            "PolicyTuning.gestureFrameMs must be in 0..${longPressMs - longPressMarginMs - 1}, got $gestureFrameMs"
        }
        require(unknownReachCells in 0..MAX_REACH_CELLS) {
            "PolicyTuning.unknownReachCells must be in 0..$MAX_REACH_CELLS, got $unknownReachCells"
        }
    }

    /**
     * When a swipe is a press, by [pressSlop], [longPressMs], [longPressMarginMs] and
     * [gestureFrameMs]; `phone_swipe` uses the same rules.
     */
    public val press: PressRules
        get() = PressRules(pressSlop, longPressMs, longPressMarginMs, gestureFrameMs)

    /**
     * Every threshold by its field name, in declaration order: what a run records (`policy/rules`),
     * so a replay can tell the values its verdicts were judged with.
     */
    public fun byName(): Map<String, Int> =
        (lengths() + distances() + limits() + durations() + margins() + reaches()).toMap()

    private fun lengths(): List<Pair<String, Int>> =
        listOf(
            "labelMax" to labelMax,
            "contextMax" to contextMax,
            "shortText" to shortText,
            "totalTextMax" to totalTextMax,
            "labelRead" to labelRead,
        )

    private fun distances(): List<Pair<String, Int>> =
        listOf(
            "titleBand" to titleBand,
            "clearNear" to clearNear,
            "rowSwipeMin" to rowSwipeMin,
            "rowMinWidth" to rowMinWidth,
            "carouselMax" to carouselMax,
            "pressSlop" to pressSlop,
        )

    private fun limits(): List<Pair<String, Int>> =
        listOf(
            "maxElements" to maxElements,
            "maxScreenText" to maxScreenText,
            "maxDepth" to maxDepth,
            "totalsRead" to totalsRead,
        )

    private fun durations(): List<Pair<String, Int>> = listOf("longPressMs" to longPressMs)

    private fun margins(): List<Pair<String, Int>> =
        listOf("longPressMarginMs" to longPressMarginMs, "gestureFrameMs" to gestureFrameMs)

    private fun reaches(): List<Pair<String, Int>> = listOf("unknownReachCells" to unknownReachCells)

    /** Constants. */
    public companion object {
        /**
         * Version of the rules and of these defaults; bumped with every change that can alter a verdict.
         * 7: "also", "and" and "then" are whole words by the same word characters on every platform,
         * ASCII ones and a non-spacing mark on a letter or digit, so on Android, whose regexes count
         * every letter and mark, a label with another letter or mark next to them can now ask
         * (policy-rules.md §8).
         * 8: rules read text the same on every platform: whitespace is the 25 White_Space characters
         * (U+0085 and the line and paragraph separators too, so "<NEL>Delete" asks), numbers and
         * amounts are in ASCII digits, an amount in other digits is unclear, so an approval does not
         * carry over, and digits of any script do not count towards [labelMax], so a short label with
         * "删除" and Arabic-Indic digits asks (policy-rules.md §8).
         * 9: a tap at a point, and typing or scrolling without a ref, planned on another snapshot
         * than the current one or naming none, are refused as stale like a ref from it
         * (policy-rules.md §6.1); a link with any control character, or with a scheme outside ASCII
         * such as the Kelvin sign for `k`, is refused as `phone_launch` refuses it (§1); a swipe
         * that presses where it starts ([press]) is judged as every tap or long press it may be, by
         * the moves it sends and the touch slop and long-press time of the display it is on, a long
         * press on the main display a frame earlier ([gestureFrameMs], or the display's sample of a
         * gesture when it says that is longer), unless the swipe itself asks more (§2); a tap at a
         * point, and the start of a swipe, are judged by every cell the down may be in, by the
         * pixels the port sends it to on the display it is on, or [unknownReachCells] either way
         * when the snapshot does not say the display (§2); when cells without any element there ask
         * more than every element it may reach, it names none, so a spend there is about the total
         * the page pays and not a price beside it (§2, §4).
         * 10: a call is judged again on the port's read just before it is made, where the screen it
         * names is not checked; a risky kind the level lets through without an approval is refused
         * there unless it is of the kind it was allowed as and asks the same card on both screens
         * (`call.changed_at_execution`, policy-rules.md §6.5).
         * 11: at execution, a touch the screen port found only with the digits of its window's
         * labels left out runs only without an approval and as a READ or a NAVIGATE
         * (`call.changed_digits`, policy-rules.md §6.5).
         * 12: a fragment of an activity's name is looked for in the snapshot's
         * [packageActivity][dev.phoneagent.core.ports.ScreenSnapshot.packageActivity] as well as in
         * its activity, so a snapshot whose top window names an ordinary page and whose package's
         * latest change names a sensitive one is refused as that one (policy-rules.md §2, §8).
         * 13: a call that may send runs only bound to what it was allowed or approved on: the
         * draft as its field holds it (not as the card masks it) and the page around the send
         * (the editable elements and the list rows that may name the recipient), compared at
         * execution against the screen it was allowed on and on the re-check against the screen
         * its card was asked on (`PolicyContext.approvedOn`, policy-rules.md §6.5); a send on a
         * screen it cannot be bound on asks at every level, its card marked unverifiable.
         * 14: the binding of a send reads the digests of the texts the screen port cut
         * ([cut][dev.phoneagent.core.ports.ScreenSnapshot.cut]), so a draft or a recipient that
         * differs only past the cut is another one, and the windows it read in part
         * ([partialWindows][dev.phoneagent.core.ports.ScreenSnapshot.partialWindows]): a send
         * whose anchor's window is one of them, or with no sure draft field found (the field
         * typed into by ref or a focused one) any of them, cannot be bound (policy-rules.md
         * §6.5), nor one on a screen not read well with no sure draft field found; and the
         * lists and rows its elements are in as the port gave them
         * ([lists][dev.phoneagent.core.ports.ScreenSnapshot.lists]), a list or a row a brief read
         * leaves out included, not as the parents of a snapshot say.
         * 15: a send's card is titled by the headings of the window the send is bound in and of
         * every window under it, each text once ([Pages.title]), and those headings are bound
         * with the send, compared one by one also between two screens it cannot be bound on, not
         * those of windows over it; a call
         * by ref whose element the fresh screen numbered anew is never let through on the
         * re-check, and the card asked again names what the call would act on there, or is marked
         * unverifiable when nothing pairs with it for sure (policy-rules.md §6.3, §8).
         * 16: typing into a field the system masks is always handed over, also one labelled as a
         * card or an ID number (§5); in a window read in part
         * ([partialWindows][dev.phoneagent.core.ports.ScreenSnapshot.partialWindows]), where the text
         * that would ask may be missing, no field is a search field (§5), so Enter and a submit
         * there send, and a generic button may send whatever was read of its dialog, unless that
         * pays already (§3.1): a send so judged asks at every level. On the re-check and at
         * execution, a call on a screen with such a window must also do the same going by what was
         * read of both screens (§6.5).
         */
        public const val RULES_VERSION: Int = 16

        private const val MAX_LENGTH = 1000
        private const val MAX_LIMIT = 10_000_000
        private const val MAX_DURATION_MS = 10_000

        /** A pixel on the shortest display a snapshot may say, in cells: 1000 / 64, rounded up. */
        private const val MAX_REACH_CELLS = 16
    }
}
