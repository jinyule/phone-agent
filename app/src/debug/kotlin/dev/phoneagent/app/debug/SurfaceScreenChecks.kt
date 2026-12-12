package dev.phoneagent.app.debug

import android.graphics.BitmapFactory
import androidx.core.graphics.get
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.Screenshot
import dev.phoneagent.app.adapters.screen.release
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/** The [SurfaceSelfCheck] steps that drive the task's screen port on the agent display. */
internal object SurfaceScreenChecks {
    private const val SAMPLE_EVERY = 16
    private const val LARGEST_FRAME = 4_096
    private const val RGB = 0xFFFFFF
    private const val MAX_BACKS = 3
    private const val READ_WAIT_MS = 5_000L
    private const val READ_POLL_MS = 100L
    private val SEARCH_NAMES = listOf("Search", "搜索")

    /**
     * Observes again after the take-back, as its caller must: accessibility may list the app's
     * window on the agent display a little after the helper has it on top, as observed under load.
     * If the first read does not show Settings, log that read and retry for up to [READ_WAIT_MS].
     */
    suspend fun readAgain(
        screen: AndroidScreen?,
        steps: SelfCheckSteps,
    ) {
        val port = screen ?: return steps.stop("read again", "no screen")
        val start = TimeSource.Monotonic.markNow()
        val first = port.snapshot()
        if (first.pkg != SETTINGS) steps.note("first read after the take-back: ${describeScreen(first)}")
        val settled =
            withTimeoutOrNull(READ_WAIT_MS) {
                var snapshot = first
                while (snapshot.pkg != SETTINGS) {
                    delay(READ_POLL_MS)
                    snapshot = port.snapshot()
                }
                snapshot
            }
        val ms = start.elapsedNow().inWholeMilliseconds
        steps.check("read again", settled != null, "${settled?.let(::describeScreen)} after $ms ms")
    }

    /**
     * Checks that a click by ref on the row starting with [rowName] opens the next page, a tap by
     * point is injected, BACK works, and HOME fails.
     */
    suspend fun input(
        port: AndroidScreen?,
        steps: SelfCheckSteps,
        rowName: String,
    ) {
        val top = port?.snapshot()
        val row = top?.find { it.name?.startsWith(rowName) == true }
        if (port == null || row == null) {
            val rows = top?.let { clickableNames(it.elements) }
            val seen = top?.let(::describeScreen)
            steps.fail("input", "no screen or no row named '$rowName…': $seen; clickable rows: $rows")
            return
        }
        val clicked = port.act(UiAction.Tap(Target.Ref(row.ref)), top.id, judged = null, check = ActionCheck.UNCHECKED)
        val moved = clicked.status == ActionOutcome.Status.Ok && openedAnotherPage(top, clicked.after)
        steps.check("click by ref", moved, describeOutcome(clicked))
        val back = port.act(UiAction.Key(SystemKey.BACK), null, judged = null, check = ActionCheck.UNCHECKED)
        steps.check("back", back.status == ActionOutcome.Status.Ok, describeOutcome(back))
        val again = port.snapshot()
        val tapped =
            again.find { it.name == row.name }?.let {
                port.act(
                    UiAction.Tap(centerOf(it)),
                    again.id,
                    judged = null,
                    check = ActionCheck.UNCHECKED,
                )
            }
        steps.check(
            "tap by point",
            tapped?.status == ActionOutcome.Status.Ok,
            tapped?.let(::describeOutcome) ?: "row gone",
        )
        port.act(UiAction.Key(SystemKey.BACK), null, judged = null, check = ActionCheck.UNCHECKED)
        val home = port.act(UiAction.Key(SystemKey.HOME), null, judged = null, check = ActionCheck.UNCHECKED)
        steps.check("home fails", home.status is ActionOutcome.Status.Failed, describeOutcome(home))
    }

    /**
     * Checks that the ImageReader frame matches the display size and is not all black.
     * Logs whether the accessibility service can also take a screenshot of the display.
     */
    suspend fun frame(
        port: AndroidScreen?,
        displayId: Int?,
        steps: SelfCheckSteps,
    ) {
        val frame = port?.frame(maxEdge = LARGEST_FRAME)
        if (frame == null || displayId == null) {
            steps.fail("frame", "no screen, display or frame")
            return
        }
        val bitmap = BitmapFactory.decodeByteArray(frame.bytes, 0, frame.bytes.size)
        val lit =
            (0 until bitmap.height step SAMPLE_EVERY).sumOf { y ->
                (0 until bitmap.width step SAMPLE_EVERY).count { x -> bitmap[x, y] and RGB != 0 }
            }
        bitmap.recycle()
        steps.check("frame size", frame.height > frame.width, "${frame.width}x${frame.height}")
        steps.check("frame lit", lit > 0, "$lit sampled pixels not black")
        val shot = AgentAccessibility.host.value?.screenshot(displayId)
        steps.note(
            "side check: accessibility takeScreenshot($displayId) = ${shot?.let(::describeShot) ?: "no service"}",
        )
        shot?.release()
    }

    /**
     * Checks that SET_TEXT can be read back, including when the test driver types on the main
     * display at the same time.
     * The search page belongs to another app and may come up after the tap has settled, so the
     * screen is read again until it is that page ([SEARCH_PACKAGE], [SEARCH_ACTIVITY]) with its
     * text field, for at most [READ_WAIT_MS] from the start of the search, its first read included;
     * the tap's outcome, how long the page took and the field's view id are noted. Only that page's
     * field is typed into and read back, a field of the window the page is in
     * ([SearchPages.fieldOf]), whose newest activity, as that window said itself ([host]'s recent
     * window-state events), is the page: a field of any other screen (another app that came up
     * meanwhile), of another window on the display beside the page, or of a window of the same app
     * that did not say so, is not touched. Just before typing, a fresh read must still show the
     * chosen field (its ref) in that window, else nothing is typed or read back. Nothing is read
     * back either when the port did not type ([ActionOutcome.Status.StaleRef] or
     * [ActionOutcome.Status.Refused]); an [ActionOutcome.Status.Failed] or
     * [ActionOutcome.Status.Ok] typing is, an Ok one also when the port typed nothing as the field
     * showed the text already ([typeInto]). The read back is the field typed into, in that window
     * ([SearchPages.readBack]), and only when it has a view id and no other field of the window had
     * it in the read just before the typing, shown or not, as far as is known: by its ref, else by
     * its view id when no other field of the window has it (what the typing brings up beside the
     * field, a clear button, gives the window new labels, so the field comes back under another
     * ref, [dev.phoneagent.app.adapters.screen.ElementIdentity]). Another field of the window is
     * never it; when none is, or the field has no view id, the read back fails and says why.
     */
    suspend fun type(
        port: AndroidScreen?,
        steps: SelfCheckSteps,
        text: String,
        host: () -> ScreenHost? = { AgentAccessibility.host.value },
    ) {
        val top = port?.snapshot()
        val search = top?.find { element -> SEARCH_NAMES.any { element.name?.contains(it, ignoreCase = true) == true } }
        if (port == null || search == null) {
            steps.fail("type", "no screen or no search: ${top?.let(::describeScreen)}")
            return
        }
        val tapped =
            port.act(UiAction.Tap(Target.Ref(search.ref)), top.id, judged = null, check = ActionCheck.UNCHECKED)
        val start = TimeSource.Monotonic.markNow()
        val pages = SearchPages(port, host)
        val page = untilSearchField(port, pages)
        val ms = start.elapsedNow().inWholeMilliseconds
        val field = page?.let(pages::fieldOf)
        val seen = page?.let(::describeScreen) ?: "no read finished"
        val found =
            if (field ==
                null
            ) {
                "no search field after $ms ms: $seen"
            } else {
                "search field after $ms ms (view id ${field.viewId})"
            }
        steps.note("tap search: ${describeOutcome(tapped)}; $found")
        val typing = field?.let { typeInto(port, pages, it, text) }
        steps.check("type", typing?.outcome?.status == ActionOutcome.Status.Ok, typing?.how ?: seen)
        val after = port.snapshot()
        val (read, which) = typing?.field?.let { pages.readBack(after, it) } ?: (null to "no field was typed into")
        steps.check("read back", read?.value == text, "field value ${read?.value} on ${describeScreen(after)}; $which")
        backTo(port, top.pkg)
    }

    /**
     * Types [text] into [field] when a fresh read still shows it on the search page, in the same
     * window: the outcome and its description, with the field as that read found it, the one to
     * read back; else no outcome, no field (nothing is read back) and a line naming that read.
     * When the port did not type ([ActionOutcome.Status.StaleRef] or
     * [ActionOutcome.Status.Refused]: nothing was done on the device), there is no field either. A
     * [ActionOutcome.Status.Failed] typing may have put some of the text in, so its field is read
     * back. An [ActionOutcome.Status.Ok] typing is read back too, though the port answers that
     * without typing when the field already showed [text]: the read back confirms what the field
     * shows, not that it was typed into.
     */
    private suspend fun typeInto(
        port: AndroidScreen,
        pages: SearchPages,
        field: SearchField,
        text: String,
    ): Typing {
        val now = port.snapshot()
        val checked = pages.fieldOf(now)?.takeIf { it.sameAs(field) }
        if (checked == null) {
            return Typing(null, "the search field left window ${field.window}: ${describeScreen(now)}", null)
        }
        val typed =
            port.act(
                UiAction.Type(Target.Ref(field.element.ref), text),
                now.id,
                judged = null,
                check = ActionCheck.UNCHECKED,
            )
        val notTyped = typed.status is ActionOutcome.Status.StaleRef || typed.status is ActionOutcome.Status.Refused
        return Typing(typed, describeOutcome(typed), checked.takeUnless { notTyped })
    }

    /**
     * The first read that is the search page with its text field, or the last read once
     * [READ_WAIT_MS] passed without one, counted from the start of the search (its first read
     * included); `null` when not even the first read finished in that time.
     */
    private suspend fun untilSearchField(
        port: AndroidScreen,
        pages: SearchPages,
    ): ScreenSnapshot? {
        var page: ScreenSnapshot? = null
        withTimeoutOrNull(READ_WAIT_MS) {
            page = port.snapshot()
            while (page?.let(pages::fieldOf) == null) {
                delay(READ_POLL_MS)
                page = port.snapshot()
            }
        }
        return page
    }

    /** BACK until [pkg] is on top again, at most [MAX_BACKS] times: one more would leave the app. */
    private suspend fun backTo(
        port: AndroidScreen,
        pkg: String?,
    ) {
        repeat(MAX_BACKS) {
            if (port.snapshot().pkg == pkg) return
            port.act(UiAction.Key(SystemKey.BACK), null, judged = null, check = ActionCheck.UNCHECKED)
        }
    }
}

internal const val SETTINGS = "com.android.settings"

/** Settings' search page, which another app shows: the only page whose field the type step types into. */
private const val SEARCH_PACKAGE = "com.google.android.settings.intelligence"
private const val SEARCH_ACTIVITY = "$SEARCH_PACKAGE.modules.search.activity.SearchActivity"

/** Settings' search page as [port] reads it, its window told by [host]'s window-state events. */
internal class SearchPages(
    private val port: AndroidScreen,
    private val host: () -> ScreenHost?,
) {
    /**
     * The text field of [snapshot] when it is Settings' search page, taken only from the window the
     * page is in as the same read found it ([AndroidScreen.DeviceChecks.topWindowOf]), when that window is of the
     * search package and the newest activity it said it is (its own window-state events on the
     * display that name an activity, [AndroidScreen.DeviceChecks.isActivity]) is the search activity. The
     * snapshot's activity is not looked at: it is that of the read's top window, and the page's
     * window is the one wanted here, which another window of the app may lie over. Else `null`.
     * A field of another window on the display at the same time is never it.
     * How many fields of the window have its view id counts every one the read walked, those it
     * does not show (not visible to the user) too: one may show once the field is typed into.
     */
    fun fieldOf(snapshot: ScreenSnapshot): SearchField? =
        pageWindowOf(snapshot)?.let { window ->
            val fields = fieldsOf(snapshot, window)
            fields.firstOrNull()?.let { first ->
                val viewId = port.deviceChecks.resourceIdOf(snapshot.id, first.ref)
                val sharing = viewId?.let { port.deviceChecks.fieldsWithResourceId(snapshot.id, window, it) }
                SearchField(first, window, viewId, sharing)
            }
        }

    /**
     * [field] as [after] shows it, when [after] is still the search page in [field]'s window: the
     * field of that window with [field]'s ref, else the only one with its view id; with how it was
     * found, or why none was. A field with a view id is read back, by its ref or its view id, only
     * when it was the only field of the window with that view id in the read [field] comes from
     * (just before the typing), shown or not: another one may take the field's place, and its ref,
     * once the field is typed into. When how many had it is not known (that read is no longer
     * kept), none is read back either. Nor is a field without a view id: a field of the same
     * identity, shown or not, may take its place and its ref, and nothing tells the two apart.
     */
    fun readBack(
        after: ScreenSnapshot,
        field: SearchField,
    ): Pair<UiElement?, String> {
        val fields = if (pageWindowOf(after) == field.window) fieldsOf(after, field.window) else null
        val viewId = field.viewId
        return when {
            fields == null -> {
                null to "not the search page in window ${field.window}"
            }

            viewId == null -> {
                null to "the field has no view id to confirm the read back"
            }

            field.sharing != 1 -> {
                null to
                    if (field.sharing == null) {
                        "which text fields of window ${field.window} had view id $viewId before the typing " +
                            "is not known"
                    } else {
                        "view id $viewId was on ${field.sharing} text fields of window ${field.window} " +
                            "before the typing"
                    }
            }

            else -> {
                val byRef = fields.firstOrNull { it.ref == field.element.ref }
                val same = fields.filter { port.deviceChecks.resourceIdOf(after.id, it.ref) == viewId }
                when {
                    byRef != null -> {
                        byRef to "by ref"
                    }

                    same.size == 1 -> {
                        same.single() to "by view id"
                    }

                    else -> {
                        null to
                            "window ${field.window} shows ${fields.size} text fields: none is ${field.element.ref}, " +
                            "${same.size} have view id $viewId"
                    }
                }
            }
        }
    }

    /** The window [snapshot] shows the search page in, when it does. */
    private fun pageWindowOf(snapshot: ScreenSnapshot): Int? =
        port.deviceChecks.topWindowOf(snapshot.id)?.takeIf { snapshot.pkg == SEARCH_PACKAGE && saidSearch(it) }

    /** The text fields of [snapshot] in [window], in screen order. */
    private fun fieldsOf(
        snapshot: ScreenSnapshot,
        window: Int,
    ): List<UiElement> = snapshot.elements.filter { it.role == ElementRole.INPUT && it.window == window }

    /** Whether the newest activity window [window] itself said it is, is the search activity. */
    private fun saidSearch(window: Int): Boolean =
        host()
            ?.recentWindowStates(port.surface.displayId)
            .orEmpty()
            .firstOrNull { event ->
                event.windowId == window && event.packageName == SEARCH_PACKAGE &&
                    event.className?.let { port.deviceChecks.isActivity(SEARCH_PACKAGE, it) } == true
            }?.className == SEARCH_ACTIVITY
}

/**
 * The search page's text field [element], in window [window] of the read that found it, with its
 * [viewId] and how many fields of that window had that view id in that read, shown or not
 * ([sharing]); [sharing] is `null` without a view id, or when that read was no longer kept to
 * count them.
 */
internal class SearchField(
    val element: UiElement,
    val window: Int,
    val viewId: String?,
    val sharing: Int?,
) {
    /** Whether [other] is the same field (ref) in the same window. */
    fun sameAs(other: SearchField): Boolean = element.ref == other.element.ref && window == other.window
}

/**
 * What typing into [field] gave: its [outcome], described by [how]. [outcome] is `null` when the
 * read just before the typing refused it, and the port was not asked to type. [field] is `null`
 * then too, and when the port did not type (its outcome is a stale ref or a refusal): no field is
 * read back.
 */
private class Typing(
    val outcome: ActionOutcome?,
    val how: String,
    val field: SearchField?,
)

/** Records that [name] could not run, as a statement for `?: return`. */
internal fun SelfCheckSteps.stop(
    name: String,
    detail: String,
) {
    fail(name, detail)
}

private fun ScreenSnapshot.find(predicate: (UiElement) -> Boolean): UiElement? = elements.firstOrNull(predicate)

private fun centerOf(element: UiElement): Target.Point =
    Target.Point((element.bounds.left + element.bounds.right) / 2, (element.bounds.top + element.bounds.bottom) / 2)

/**
 * The names in [elements] that are clickable or inside a clickable one (a row and its texts), in
 * screen order, each once: what a `--row` prefix can be taken from when none matched.
 */
internal fun clickableNames(elements: List<UiElement>): List<String> {
    val byRef = elements.associateBy { it.ref }
    val clickable = HashMap<ElementRef, Boolean>()

    fun inClickable(element: UiElement): Boolean =
        clickable.getOrPut(element.ref) {
            ElementState.CLICKABLE in element.states || element.parent?.let(byRef::get)?.let(::inClickable) == true
        }
    return elements.filter(::inClickable).mapNotNull { it.name }.distinct()
}

/**
 * Whether [after] shows another page than [before]: another package, or other elements by role and
 * name. Activities are not compared: a page that has not yet said its activity names none, as the
 * page it was opened from may too.
 */
internal fun openedAnotherPage(
    before: ScreenSnapshot,
    after: ScreenSnapshot?,
): Boolean = after != null && (after.pkg != before.pkg || shown(after) != shown(before))

private fun shown(snapshot: ScreenSnapshot) = snapshot.elements.map { it.role to it.name }

internal fun describeScreen(snapshot: ScreenSnapshot): String =
    "screen ${snapshot.id} pkg=${snapshot.pkg} activity=${snapshot.activity} elements=${snapshot.elements.size}"

internal fun describeOutcome(outcome: ActionOutcome): String =
    "status=${outcome.status} effect=${outcome.effect} after=${outcome.after?.let(::describeScreen)}"

private fun describeShot(shot: Screenshot): String =
    when (shot) {
        is Screenshot.Captured -> "captured ${shot.bitmap.width}x${shot.bitmap.height}"
        Screenshot.Secure -> "secure"
        is Screenshot.Failed -> "failed ${shot.code}"
    }
