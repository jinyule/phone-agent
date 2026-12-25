package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ListRow
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement

/**
 * What a call that may send is bound to on one screen (policy-rules.md §6.5): the draft it sends
 * and the part of the page that may say to whom, as the screen holds them, not as a card shows
 * them (the draft masked, each heading's text once, nothing of what the port cut). Compared
 * between the screen a call was allowed or approved on and the one it is judged on again
 * ([sameSend]).
 */
internal sealed interface Binding {
    /** The call sends nothing on that screen: there is nothing to bind. */
    data object None : Binding

    /**
     * The [draft], the field the call types into or the field a tap or Enter sends (the focused
     * one, else the only one), `null` when there is none; the [scope] around the send, in
     * reading order ([SendBindings]); and the [headings] of the anchor's window and of each window
     * under it ([Pages.headings]).
     */
    data class Bound(
        val draft: BoundElement?,
        val scope: List<BoundElement>,
        val headings: List<BoundElement>,
    ) : Binding

    /**
     * The screen does not let the policy read what is sent or to whom. The [headings] it did read
     * are those [Bound] would hold.
     */
    data class Unknown(
        val headings: List<BoundElement>,
    ) : Binding
}

/**
 * One element as a binding compares it: its role, name, value, hint, whether it is secret (a
 * password field has no value: it is told by being secret, with its name and hint), checked or
 * selected, and the digests of its name and value where the port cut them ([nameCut], [valueCut]:
 * [ScreenSnapshot.cut]; `null` where it did not), so that texts that differ only past the cut
 * differ, and a cut one differs from one that was not cut. Not its ref, bounds or other states.
 */
internal data class BoundElement(
    val role: ElementRole,
    val name: String?,
    val value: String?,
    val hint: String?,
    val secret: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val nameCut: String? = null,
    val valueCut: String? = null,
)

/**
 * Whether [before] and [now] bind a send alike. [Binding.Unknown] is like nothing, itself
 * included, unless [approved]: once the user approved a card saying that the send cannot be
 * checked, two screens that cannot be read are alike when their headings are, one by one: a card
 * writes a text once and joins the headings, so other headings can make an equal card. A screen
 * that can be read and one that cannot are never alike.
 */
internal fun sameSend(
    before: Binding,
    now: Binding,
    approved: Boolean,
): Boolean = before == now && (approved || before !is Binding.Unknown)

/**
 * Binds a call that may send to [Binding.Bound] on a screen (policy-rules.md §6.5):
 * - the draft: the field the call types into, with the text it will hold, else the focused or
 *   only field ([Fields.typingTarget]), with the text it holds, unmasked;
 * - the scope: in the window of the anchor (the element the call acts on, else the draft; every
 *   window when neither, or the anchor's is not known), every editable element, and the elements
 *   in lists, each list above them either holding an editable element (a form laid out as a list:
 *   all its rows) or the anchor (only the anchor's row, the list's child it is in). Elements
 *   outside lists that are not editable are left out: a status under the title, a count on a back
 *   button, a clock change on their own, and the screen port pairs them for every action already.
 *   Lists that hold neither, a conversation's messages, a feed, are left out too. Which lists
 *   and rows an element is in is what the port gave ([ScreenSnapshot.lists]), whatever the detail
 *   shows; on a screen without it, what the elements' parents say;
 * - the headings of the anchor's window and of every window under it ([Pages.headings]): what
 *   says to whom on a page under a dialog or a sheet the send is made in, whose own heading
 *   ("确定发送吗？") may not; not those of windows over it (a notification), whose changes say
 *   nothing of the send. Without an anchor, or with none of these, the screen's heading.
 *
 * Texts the port cut are bound by the digests it gave of them ([ScreenSnapshot.cut]): a draft typed
 * over replaces its old value, digest and all; one typed after it keeps it.
 *
 * [Binding.Unknown] on a screen beyond the policy's limits ([Reading.readable]); on one that is not
 * read well ([TreeQuality] other than GOOD) where no sure draft field is found: what is sent may
 * then be drawn where the tree does not reach, and the only field read be a search or an address
 * field over it; and on one whose anchor's window the port read in part
 * ([ScreenSnapshot.partialWindows]; any window, when the anchor's is not known or no sure draft
 * field is found, the field typed into by ref or a focused one: a field taken for being the only
 * one read, typing without a ref into it included, may stand before the draft field in what was
 * not read): the draft, or what says to whom, may be in what it did not read. It holds the headings
 * all the same.
 */
internal class SendBindings(
    private val reading: Reading,
) {
    /**
     * The anchor of what [step] sends on [screen], whose window the send is bound in ([of]): the
     * element the call acts on, else, for a step on the screen that does not type, the field a tap
     * or Enter sends ([Fields.typingTarget]); `null` when neither.
     */
    fun anchor(
        step: Step,
        intent: ActionIntent,
        screen: ScreenSnapshot,
    ): UiElement? =
        intent.target ?: reading.fields.typingTarget(screen).takeIf { step is ScreenStep && step !is Step.Type }

    fun of(
        step: ScreenStep,
        intent: ActionIntent,
        screen: ScreenSnapshot,
    ): Binding {
        val typed = step as? Step.Type
        val draft = if (typed != null) intent.target else reading.fields.typingTarget(screen)
        val anchor = intent.target ?: draft
        val window = anchor?.window
        val boundOf = held(screen, draft, typed)
        val headings = reading.pages.headings(screen, window).map(boundOf)
        // Only the field typed into by ref or a focused one is the draft field for sure. Without one, or
        // with one taken for being the only field read (typing without a ref included), the draft may
        // be in what the port did not read of any window.
        val sure = draft != null && (typed?.aim != null || ElementState.FOCUSED in draft.states)
        val partial =
            screen.partialWindows.let { if (window == null || !sure) it.isNotEmpty() else window in it }
        val guessed = !sure && screen.quality != TreeQuality.GOOD
        return if (!reading.readable(screen) || partial || guessed) {
            Binding.Unknown(headings)
        } else {
            Binding.Bound(draft?.let(boundOf), scope(screen, anchor).map(boundOf), headings)
        }
    }

    /** The elements of [screen] around a send at [anchor] that may say to whom, in reading order. */
    private fun scope(
        screen: ScreenSnapshot,
        anchor: UiElement?,
    ): List<UiElement> {
        val index = ScreenIndex.of(screen)
        val window = anchor?.window
        val placesOf = places(screen, index)
        val forms = index.editables.flatMapTo(HashSet()) { placesOf(it).map(ListRow::list) }
        val rows = anchor?.let(placesOf).orEmpty().associate { it.list to it.row }
        return screen.elements.filter { element ->
            (window == null || element.window == window) && inScope(element, placesOf(element), forms, rows)
        }
    }

    /** Each element of [screen] as it is bound, the [draft] field as [typed] leaves it. */
    private fun held(
        screen: ScreenSnapshot,
        draft: UiElement?,
        typed: Step.Type?,
    ): (UiElement) -> BoundElement {
        // A masked field's text is never read: it is bound by being masked, its hint and its name,
        // whatever is typed into it.
        val typedText = if (typed == null || draft == null || draft.secret) null else typedValue(typed, draft)
        // Typed over, the field's old value and its digest are gone; typed after, they are part of it.
        val replaced = typed != null && !typed.append
        return { element ->
            val cut = screen.cut[element.ref]
            if (typed == null || element.ref != draft?.ref) {
                bound(element, cut)
            } else {
                val held = bound(element, if (replaced) cut?.copy(value = null) else cut)
                if (typedText == null) held else held.copy(value = typedText)
            }
        }
    }

    /** What [field] will hold once [typed] typed into it ([Cards.forCall]'s content). */
    private fun typedValue(
        typed: Step.Type,
        field: UiElement,
    ): String = if (typed.append) field.value.orEmpty() + typed.text else typed.text

    /**
     * Editable, or in lists only ([places]: the lists it is in, each with its row), each holding an
     * editable element ([forms]) or the anchor with [element] in the anchor's row ([rows]: for each
     * list the anchor is in, its row).
     */
    private fun inScope(
        element: UiElement,
        places: List<ListRow>,
        forms: Set<Int>,
        rows: Map<Int, Int>,
    ): Boolean =
        Elements.editable(element) ||
            (places.isNotEmpty() && places.all { it.list in forms || rows[it.list] == it.row })

    /**
     * The lists each element of [screen] is in, outermost first, each with the row of it the
     * element is in: as the port gave them ([ScreenSnapshot.lists]), else from the elements'
     * parents, the lists and rows numbered by their positions on [screen].
     */
    private fun places(
        screen: ScreenSnapshot,
        index: ScreenIndex,
    ): (UiElement) -> List<ListRow> {
        val given = screen.lists
        if (given != null) return { given[it.ref].orEmpty() }
        val positions = screen.elements.withIndex().associate { (i, e) -> e.ref to i }
        return { element ->
            val places = ArrayList<ListRow>()
            var below = element
            for (above in index.ancestors(element)) {
                if (above.role == ElementRole.LIST) {
                    places += ListRow(positions.getValue(above.ref), positions.getValue(below.ref))
                }
                below = above
            }
            places.asReversed()
        }
    }

    private fun bound(
        element: UiElement,
        cut: CutText?,
    ): BoundElement =
        BoundElement(
            role = element.role,
            name = element.name,
            value = element.value,
            hint = element.hint,
            secret = element.secret,
            checked = ElementState.CHECKED in element.states,
            selected = ElementState.SELECTED in element.states,
            nameCut = cut?.name,
            valueCut = cut?.value,
        )
}
