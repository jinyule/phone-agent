package dev.phoneagent.core.ports

import dev.phoneagent.core.ids.SnapshotId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Normalized screen coordinates shared by [Bounds], [Target.Point] and the model-facing screen
 * format (phase1 §4): both axes run from 0 to [MAX] inclusive, independent of the display size.
 */
public object ScreenCoordinates {
    /** Largest coordinate on either axis. */
    public const val MAX: Int = 999

    /** Whether [value] is a valid coordinate. */
    public fun isValid(value: Int): Boolean = value in 0..MAX
}

/** Which display a [ScreenPort] drives. */
@Serializable
public data class SurfaceRef(
    /** Android display id. */
    val displayId: Int,
    /** Whether this is the agent's background display or the user's main display. */
    val kind: SurfaceKind,
)

/** Kind of display behind a [SurfaceRef]. */
@Serializable
public enum class SurfaceKind {
    /** Background virtual display owned by one task (D5). */
    AGENT,

    /** The physical screen the user is looking at. */
    MAIN,
}

/**
 * One observation of a surface (phase1 §3.3). Immutable; actions name the [id] they were planned on.
 *
 * @property id unique within the task; the screen format prints it (`screen s12`).
 * @property surface the display observed.
 * @property pkg foreground package, or `null` when the window has none (e.g. a system overlay).
 * @property activity the activity of the window [pkg] comes from, by that window's own
 *   window-state change, or `null` when unknown.
 * @property elements accessibility elements in reading order: window by window, top-most first,
 *   each window's elements together (the policy takes the windows read after one as under it: a
 *   window read out of this order, the chat under a send's dialog read before it, is taken as over
 *   the dialog, and its heading is neither on the send's card nor bound with it); refs are unique
 *   within the snapshot.
 * @property ocr text found by OCR that the tree lacks; `null` = OCR not run, empty = ran and found nothing new.
 * @property quality how much the tree can be trusted; decides whether a frame is attached.
 * @property flags page-level facts the formatter, policy and loop react to.
 * @property fingerprint stable digest of window, roles, names and bounds; equal fingerprints = no visible change.
 * @property detail the detail the port actually read this screen at, filled in by the port: for
 *   [ScreenPort.snapshot] the one asked for, for a read-back after an action or launch the one the
 *   port read it at. Metadata for the runtime (a re-check reads its fresh screen at the detail of
 *   the screen the call was planned on); the screen format does not print it. Left out of the
 *   encoding when [SnapshotDetail.BRIEF], so a log without it reads as BRIEF.
 * @property touch how the display takes touches when it was read ([TouchSurface]), filled in by
 *   the port; `null` when the port does not know, and then the policy judges swipes by its own
 *   bounds ([PressRules]). Metadata the screen format does not print; left out of the encoding
 *   when `null`, so a log without it reads as `null`.
 * @property packageActivity the activity of [pkg]'s latest window-state change on this display,
 *   whichever window it came from, filled in by the port; `null` when it is [activity] or there is
 *   none. [activity] is the top window's own, `null` when that window said none (a dialog or a
 *   popup over an activity, one whose own change was not seen): this is what such a window may
 *   belong to. For the policy alone, which reads both: the screen format does not print it, the
 *   fingerprint does not digest it, and it is not in a model request. Left out of the encoding when
 *   `null`, so a log without it reads as `null`.
 * @property cut for each element shown whose own label or value the port cut ([UiElement.name] and
 *   [UiElement.value] keep at most 500 characters), by its ref, a digest of the whole text
 *   ([CutText]), filled in by the port; a name an element borrows from its descendants is not
 *   given one (each of them is an element of its own). So the policy tells apart two texts that
 *   differ only past the cut (policy-rules §6.5).
 * @property partialWindows ids of the windows ([UiElement.window]) the port read in part: some node
 *   of theirs was not walked (deeper than it reads, past its node budget, or a child it could not
 *   read), so what they hold may lack an element, the draft of a send among them; or an app's
 *   window whose root it could not read, which holds no element at all, and so counts only where
 *   no element places the send in a window (no sure draft field found, or the anchor's window not
 *   known). Filled in by the port.
 * @property lists for each element shown that is in a list, by its ref, the lists it is in,
 *   outermost first, each with the row of it the element is in ([ListRow]), whatever [detail]
 *   shows: a list or a row the snapshot leaves out still counts. A list is a node the port takes
 *   for one ([ElementRole.LIST]); its row is its child the element is in, or is. Filled in by the
 *   port for every snapshot it reads, empty when no element is in a list; `null` on a screen not
 *   read by it, and then the policy goes by [UiElement.parent].
 *
 * [cut], [partialWindows] and [lists] are for the policy alone, as [packageActivity] is: the screen
 * format does not print them, the fingerprint does not digest them, they are not in a model
 * request, and a withheld copy clears them. [cut] and [partialWindows] are left out of the
 * encoding when empty, so a log without them reads as empty; [lists] when `null`, so a log
 * without it reads as `null`.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ScreenSnapshot(
    val id: SnapshotId,
    val surface: SurfaceRef,
    val pkg: String?,
    val activity: String?,
    val elements: List<UiElement>,
    val ocr: List<OcrLine>?,
    val quality: TreeQuality,
    val flags: Set<ScreenFlag>,
    val fingerprint: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val detail: SnapshotDetail = SnapshotDetail.BRIEF,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val touch: TouchSurface? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val packageActivity: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val cut: Map<ElementRef, CutText> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val partialWindows: Set<Int> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val lists: Map<ElementRef, List<ListRow>>? = null,
) {
    init {
        val duplicate =
            elements
                .groupingBy { it.ref }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        require(duplicate.isEmpty()) { "Snapshot $id has duplicate element refs: $duplicate" }
    }
}

/**
 * Digests of the whole texts of one element the port cut ([ScreenSnapshot.cut]): each is keyed
 * with a key the port holds in memory alone, one per port, so the same text has the same digest
 * on every screen one port reads, and the part past the cut cannot be found from the digest and
 * the logged start of the text. Compared only for equality, never shown.
 *
 * @property name digest of the element's whole label, `null` when it was not cut.
 * @property value digest of the element's whole value, `null` when it was not cut.
 */
@Serializable
public data class CutText(
    val name: String? = null,
    val value: String? = null,
)

/**
 * A list an element is in and the row of it the element is in ([ScreenSnapshot.lists]), each by
 * the number of its node in the walk the port made for that snapshot: they tell lists and rows
 * apart within it and mean nothing in another one.
 *
 * @property list the list's node.
 * @property row the list's child the element is in, or the element itself.
 */
@Serializable
public data class ListRow(
    val list: Int,
    val row: Int,
)

/**
 * Handle of an element inside one snapshot, written without the `@` the screen format prints
 * (`e12` is shown as `@e12`): a lowercase prefix and a positive number.
 */
@Serializable
@JvmInline
public value class ElementRef(
    /** E.g. `e12`; prefix `[a-z]+`, number without leading zeros. */
    public val value: String,
) {
    init {
        require(ELEMENT_REF.matches(value)) { "ElementRef must look like 'e12' (no '@'), got '$value'" }
    }

    override fun toString(): String = value
}

private val ELEMENT_REF = Regex("[a-z]+[1-9][0-9]*")

/**
 * One accessibility element, already normalized for the model.
 *
 * @property ref handle within the snapshot.
 * @property role coarse kind used by the formatter and policy.
 * @property name accessible name or visible label; `null` when the element has none.
 * @property value current text of editable or stateful elements; always `null` when [secret].
 * @property hint placeholder or hint text; `null` when none.
 * @property bounds position in normalized coordinates.
 * @property states interaction states.
 * @property secret password-like field: content never leaves the device, only this flag.
 * @property parent enclosing element in this snapshot (e.g. the scrollable list), or `null` at top level.
 * @property window window the element belongs to, for stale-ref matching; `null` when unknown.
 * @property resourceId Android view id name, or `null`.
 */
@Serializable
public data class UiElement(
    val ref: ElementRef,
    val role: ElementRole,
    val name: String? = null,
    val value: String? = null,
    val hint: String? = null,
    val bounds: Bounds,
    val states: Set<ElementState> = emptySet(),
    val secret: Boolean = false,
    val parent: ElementRef? = null,
    val window: Int? = null,
    val resourceId: String? = null,
) {
    init {
        require(!secret || value == null) { "Secret element $ref must not carry a value" }
    }
}

/** Coarse element kinds; the formatter localizes them and the policy keys rules on them. */
@Serializable
public enum class ElementRole {
    /** Clickable control. */
    BUTTON,

    /** Static text. */
    TEXT,

    /** Editable text field. */
    INPUT,

    /** Image or icon without text. */
    IMAGE,

    /** Checkbox. */
    CHECKBOX,

    /** On/off switch. */
    SWITCH,

    /** Radio button. */
    RADIO,

    /** Scrollable list or grid. */
    LIST,

    /** Tab in a tab bar. */
    TAB,

    /** Hyperlink. */
    LINK,

    /** Wheel or spinner picker (target of [UiAction.SetWheel]). */
    PICKER,

    /** Progress indicator. */
    PROGRESS,

    /** Layout container that is kept only because it groups children. */
    CONTAINER,

    /** Anything else. */
    OTHER,
}

/** Interaction states of a [UiElement]. */
@Serializable
public enum class ElementState {
    /** Responds to tap. */
    CLICKABLE,

    /** Responds to long press. */
    LONG_CLICKABLE,

    /** Accepts text input. */
    EDITABLE,

    /** Scrolls. */
    SCROLLABLE,

    /** Has input focus. */
    FOCUSED,

    /** Checked or switched on. */
    CHECKED,

    /** Selected (e.g. the current tab). */
    SELECTED,

    /** Present but disabled. */
    DISABLED,
}

/** Axis-aligned box in normalized coordinates, edges inclusive. */
@Serializable
public data class Bounds(
    /** Left edge, 0–999. */
    val left: Int,
    /** Top edge, 0–999. */
    val top: Int,
    /** Right edge, `left`–999. */
    val right: Int,
    /** Bottom edge, `top`–999. */
    val bottom: Int,
) {
    init {
        require(
            ScreenCoordinates.isValid(left) &&
                ScreenCoordinates.isValid(top) &&
                ScreenCoordinates.isValid(right) &&
                ScreenCoordinates.isValid(bottom) &&
                left <= right &&
                top <= bottom,
        ) { "Invalid bounds [$left,$top,$right,$bottom]" }
    }

    /** The center point, rounded down. */
    public fun center(): Target.Point = Target.Point((left + right) / 2, (top + bottom) / 2)
}

/**
 * A line of text recognized by OCR.
 *
 * @property text recognized text.
 * @property bounds position in normalized coordinates.
 * @property confidence recognizer confidence in 0–1, or `null` when the recognizer reports none.
 */
@Serializable
public data class OcrLine(
    val text: String,
    val bounds: Bounds,
    val confidence: Double? = null,
) {
    init {
        require(confidence == null || confidence in 0.0..1.0) { "OCR confidence must be in 0..1, got $confidence" }
    }
}

/** How usable the accessibility tree is (decides whether a frame is attached, phase1 D6). */
@Serializable
public enum class TreeQuality {
    /** Enough named elements to act on. */
    GOOD,

    /** Some elements, but large unlabeled areas (games, canvases, WebViews without a11y). */
    SPARSE,

    /** No usable elements. */
    EMPTY,
}

/** Page-level facts derived from the tree, OCR and window state. */
@Serializable
public enum class ScreenFlag {
    /** FLAG_SECURE page: frames are black, never send them. */
    SECURE,

    /** A soft keyboard is showing. */
    KEYBOARD,

    /** A system picker or chooser (share sheet, file picker, permission dialog) is in front. */
    SYSTEM_PICKER,

    /** A login page. */
    LOGIN,

    /** A captcha or human verification. */
    CAPTCHA,

    /** A payment or checkout page. */
    PAYMENT,

    /** The app says the user is acting too fast or is rate limited. */
    RATE_LIMIT,

    /** The device is locked or the screen is off (D11: tasks pause). */
    LOCKED,

    /**
     * No window to read on the display, still so after the port read it again for a while: an app
     * still coming up, or a window that is not reported, such as a system dialog. The snapshot has
     * no elements.
     */
    NO_WINDOW,

    /**
     * The policy refused to show this screen to the model (policy-rules §6.4): a copy that keeps
     * only the id, surface, pkg and detail of the screen read, with no content. Only the runtime
     * sets it, on the copy it gives a tool; ports never set it, and logged screens never carry it.
     */
    WITHHELD,
}

/**
 * Change between two snapshots of the same surface as the model reads them (phase1 §4): by the
 * lines of the screen format (one per printed element, with the texts a row absorbs) and by the
 * OCR lines. Applying it to what the model saw of the earlier snapshot gives what it would see of
 * the later one: an element in none of the lists still shows the same line under the same ref.
 *
 * Both snapshots come from the same [ScreenPort], so an equal ref is the same element; elements
 * are paired only by ref, and a ref that changes is one element removed and one added.
 *
 * @property base the earlier snapshot, the one compared with (`before` of [SnapshotAnalyzer.diff]).
 *   The runtime shows a diff only when that snapshot is the latest screen the model saw (phase1
 *   §3.8); otherwise it gives the tool the outcome without its diff.
 * @property added printed elements whose ref the earlier snapshot did not show (`+`), as they are now.
 * @property removed refs the earlier snapshot showed that the later one no longer shows: the
 *   element went away, was hidden or absorbed, got a new ref, or its ref went to an element that
 *   is not shown (`-`). A ref of [added] or [changed] is never in it.
 * @property changed printed elements shown under the same ref in both snapshots that read
 *   differently (text, absorbed texts, value, hint, states, printed coordinates) or moved to
 *   another parent, as they are now (`~`).
 * OCR lines are compared only when the later snapshot was read with OCR (`ocr` not `null`): a
 * later read without OCR says nothing about the earlier lines, so none of them is removed.
 *
 * @property ocrAdded OCR lines of the later snapshot whose text or place is new; with no OCR on
 *   the earlier snapshot, all of its lines.
 * @property ocrRemoved OCR lines of the earlier snapshot that are gone from the later one's OCR; a
 *   line that moved is in both lists (removed at its old place, added at its new one).
 * @property ocrUnverified the earlier snapshot had OCR lines and the later one was read without
 *   OCR, so whether they are still there, and where, is not known. Not a change: [isEmpty] does
 *   not look at it.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ScreenDiff(
    val base: SnapshotId,
    val added: List<UiElement> = emptyList(),
    val removed: List<ElementRef> = emptyList(),
    val changed: List<UiElement> = emptyList(),
    // Left out when empty or false, so logs written before these fields existed read and write the same.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val ocrAdded: List<OcrLine> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val ocrRemoved: List<OcrLine> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val ocrUnverified: Boolean = false,
) {
    /** Whether nothing is known to have changed ([ocrUnverified] aside). */
    public val isEmpty: Boolean
        get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty() && ocrAdded.isEmpty() && ocrRemoved.isEmpty()
}
