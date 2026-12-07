package dev.phoneagent.app.debug

import android.graphics.BitmapFactory
import androidx.core.graphics.get
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.Screenshot
import dev.phoneagent.app.adapters.screen.release
import dev.phoneagent.app.service.AgentAccessibility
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

    /** Settings' search page, which another app shows: the only page whose field the step types into. */
    private const val SEARCH_PACKAGE = "com.google.android.settings.intelligence"
    private const val SEARCH_ACTIVITY = "$SEARCH_PACKAGE.modules.search.activity.SearchActivity"

    /**
     * Observes again after the take-back, as its caller must: accessibility may list the app's
     * window on the agent display a little after the helper has it on top (seen once under load,
     * run9), so the first read that is not Settings is noted and the read repeated for [READ_WAIT_MS].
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
     * Scenario 2: a click by ref on the row named [rowName]… opens the next page, a tap by point is
     * injected, BACK works, HOME fails.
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
        val clicked = port.act(UiAction.Tap(Target.Ref(row.ref)), top.id, judged = null)
        val moved = clicked.status == ActionOutcome.Status.Ok && clicked.after?.activity != top.activity
        steps.check("click by ref", moved, describeOutcome(clicked))
        val back = port.act(UiAction.Key(SystemKey.BACK), null, judged = null)
        steps.check("back", back.status == ActionOutcome.Status.Ok, describeOutcome(back))
        val again = port.snapshot()
        val tapped =
            again.find { it.name == row.name }?.let {
                port.act(
                    UiAction.Tap(centerOf(it)),
                    again.id,
                    judged = null,
                )
            }
        steps.check(
            "tap by point",
            tapped?.status == ActionOutcome.Status.Ok,
            tapped?.let(::describeOutcome) ?: "row gone",
        )
        port.act(UiAction.Key(SystemKey.BACK), null, judged = null)
        val home = port.act(UiAction.Key(SystemKey.HOME), null, judged = null)
        steps.check("home fails", home.status is ActionOutcome.Status.Failed, describeOutcome(home))
    }

    /** Scenario 3: a frame from the ImageReader, of the display's size and not all black; D1's side check. */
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
     * Scenario 4 (and 6, with the script typing on the main display meanwhile): SET_TEXT read back.
     * The search page belongs to another app and may come up after the tap has settled, so the
     * screen is read again until it is that page ([SEARCH_PACKAGE], [SEARCH_ACTIVITY]) with its
     * text field, for at most [READ_WAIT_MS] from the start of the search, its first read
     * included; the tap's outcome and how long the page took are noted. Only that page's field is
     * typed into and read back, a field of the window the page is in ([searchFieldOf]): a field of
     * any other screen (another app that came up meanwhile), or of another window on the display
     * beside the page, is not touched. Just before typing, a fresh read must still show the chosen
     * field (its ref) in that window. The read back is the page's field in that window, whatever
     * its ref: what the typing brings up beside the field (a clear button) gives the window new
     * labels, so the field comes back as another element ([dev.phoneagent.app.adapters.screen.ElementIdentity]).
     * When the window shows no field, the read back fails, whatever another window shows.
     */
    suspend fun type(
        port: AndroidScreen?,
        steps: SelfCheckSteps,
        text: String,
    ) {
        val top = port?.snapshot()
        val search = top?.find { element -> SEARCH_NAMES.any { element.name?.contains(it, ignoreCase = true) == true } }
        if (port == null || search == null) {
            steps.fail("type", "no screen or no search: ${top?.let(::describeScreen)}")
            return
        }
        val tapped = port.act(UiAction.Tap(Target.Ref(search.ref)), top.id, judged = null)
        val start = TimeSource.Monotonic.markNow()
        val page = untilSearchField(port)
        val ms = start.elapsedNow().inWholeMilliseconds
        val field = page?.let { searchFieldOf(port, it) }
        val seen = page?.let(::describeScreen) ?: "no read finished"
        val found = if (field == null) "no search field after $ms ms: $seen" else "search field after $ms ms"
        steps.note("tap search: ${describeOutcome(tapped)}; $found")
        val (typed, how) = if (field == null) null to seen else typeInto(port, field, text)
        steps.check("type", typed?.status == ActionOutcome.Status.Ok, how)
        val after = port.snapshot()
        val read = field?.let { chosen -> searchFieldOf(port, after)?.takeIf { it.window == chosen.window } }?.element
        steps.check("read back", read?.value == text, "field value ${read?.value} on ${describeScreen(after)}")
        backTo(port, top.pkg)
    }

    /**
     * Types [text] into [field] when a fresh read still shows it on the search page, in the same
     * window: the outcome and its description; else no outcome, and a line naming that read.
     */
    private suspend fun typeInto(
        port: AndroidScreen,
        field: SearchField,
        text: String,
    ): Pair<ActionOutcome?, String> {
        val now = port.snapshot()
        if (searchFieldOf(port, now)?.sameAs(field) != true) {
            return null to "the search field left window ${field.window}: ${describeScreen(now)}"
        }
        val typed = port.act(UiAction.Type(Target.Ref(field.element.ref), text), now.id, judged = null)
        return typed to describeOutcome(typed)
    }

    /**
     * The first read that is the search page with its text field, or the last read once
     * [READ_WAIT_MS] passed without one, counted from the start of the search (its first read
     * included); `null` when not even the first read finished in that time.
     */
    private suspend fun untilSearchField(port: AndroidScreen): ScreenSnapshot? {
        var page: ScreenSnapshot? = null
        withTimeoutOrNull(READ_WAIT_MS) {
            page = port.snapshot()
            while (page?.let { searchFieldOf(port, it) } == null) {
                delay(READ_POLL_MS)
                page = port.snapshot()
            }
        }
        return page
    }

    /**
     * The text field of [snapshot] when it is Settings' search page (package and activity), taken
     * only from the window the page is in as the same read found it ([AndroidScreen.topWindowOf]);
     * else `null`. A field of another window on the display at the same time is never it.
     */
    private fun searchFieldOf(
        port: AndroidScreen,
        snapshot: ScreenSnapshot,
    ): SearchField? {
        val window = port.topWindowOf(snapshot.id)
        val field =
            snapshot
                .find { it.role == ElementRole.INPUT && it.window == window }
                ?.takeIf { snapshot.pkg == SEARCH_PACKAGE && snapshot.activity == SEARCH_ACTIVITY }
        return if (window != null && field != null) SearchField(field, window) else null
    }

    /** BACK until [pkg] is on top again, at most [MAX_BACKS] times: one more would leave the app. */
    private suspend fun backTo(
        port: AndroidScreen,
        pkg: String?,
    ) {
        repeat(MAX_BACKS) {
            if (port.snapshot().pkg == pkg) return
            port.act(UiAction.Key(SystemKey.BACK), null, judged = null)
        }
    }
}

internal const val SETTINGS = "com.android.settings"

/** The search page's text field [element], in window [window] of the read that found it. */
private class SearchField(
    val element: UiElement,
    val window: Int,
) {
    /** Whether [other] is the same field (ref) in the same window. */
    fun sameAs(other: SearchField): Boolean = element.ref == other.element.ref && window == other.window
}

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
