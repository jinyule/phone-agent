package dev.phoneagent.app.signin

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.app.UiAutomation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The window in front as the user sees it, driven by what it shows: Compose answers no search by
 * text, so the nodes are walked. What is looked for is scrolled to: only what is on the screen is
 * among the nodes. Every wait ends after [WAIT_MS], for the browser after [BROWSER_MS], by failing
 * with the texts shown.
 */
internal class ShownScreen(
    instrumentation: Instrumentation,
) {
    private val automation: UiAutomation =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val app = instrumentation.targetContext.packageName

    /** The package of the window in front, `null` between two windows. */
    private val front: String? get() = automation.rootInActiveWindow?.packageName?.toString()

    /** Whether the app's window is the one in front. */
    val showsApp: Boolean get() = front == app

    /** Gives the app the runtime [permission], so that it does not ask for it. */
    fun grant(permission: String) = automation.grantRuntimePermission(app, permission)

    /** Waits until [text] is shown, exactly so, on an element that is enabled, and gives that element. */
    fun find(text: String): AccessibilityNodeInfo = reach("\"$text\"") { it.says(text) }

    /** Waits until nothing shown says [text]. */
    fun gone(text: String) {
        await("no \"$text\"") { nodes().none { it.says(text) }.takeIf { it } }
    }

    /** Taps the element that says [text], once it is there and enabled. */
    fun tap(text: String) = click(find(text), text)

    /** Taps the element with the test tag [tag], once it is there and enabled: for a text that others show too. */
    fun tapTagged(tag: String) = click(reach(tag) { it.hasTag(tag) }, tag)

    private fun click(
        node: AccessibilityNodeInfo,
        what: String,
    ) = check(target(node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "\"$what\" took no click" }

    /** Fills the only text field shown with [text]. */
    fun type(text: String) {
        val field = await("a text field") { nodes().singleOrNull { it.isEditable } }
        val arguments = Bundle()
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) { "the field took no text" }
    }

    /** Waits until the only text field shown holds [text]. */
    fun awaitTyped(text: String) {
        await("text field with \"$text\"") {
            nodes().singleOrNull { it.isEditable }?.takeIf {
                it.text?.toString() ==
                    text
            }
        }
    }

    /** What the only text field shown holds. */
    fun typed(): String = await("a text field") { nodes().singleOrNull { it.isEditable } }.text?.toString().orEmpty()

    /**
     * Goes back from the browser until the app is in front again. It goes back once more only when the
     * last time changed nothing for [FRONT_MS]: once too often would leave the page of the app too.
     */
    fun backToApp() {
        await("the app in front") {
            val before = front
            if (before != null && before != app) {
                automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                val end = SystemClock.elapsedRealtime() + FRONT_MS
                while (SystemClock.elapsedRealtime() < end && front == before) SystemClock.sleep(POLL_MS)
            }
            showsApp.takeIf { it }
        }
    }

    /** Waits until something other than the app is in front; a browser that was not running takes its time. */
    fun awaitBrowser() {
        await("the browser in front", BROWSER_MS) { front?.let { it != app }?.takeIf { it } }
    }

    /** Waits until [get] gives something, for [forMs]; [what] names it when it does not. */
    fun <T : Any> await(
        what: String,
        forMs: Long = WAIT_MS,
        get: () -> T?,
    ): T {
        val end = SystemClock.elapsedRealtime() + forMs
        while (SystemClock.elapsedRealtime() < end) {
            get()?.let { return it }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("no $what within $forMs ms; $front shows: ${nodes().mapNotNull { it.text }}")
    }

    /** Waits for an enabled element that [matches], scrolling down and up again while there is none. */
    private fun reach(
        what: String,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        var action = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        return await(what) {
            val shown = nodes()
            val found = shown.firstOrNull(matches)
            if (found == null) {
                val scrolled = shown.firstOrNull { it.isScrollable }?.performAction(action)
                if (scrolled == true) SystemClock.sleep(SCROLL_MS)
                if (scrolled == false) action = opposite(action)
            }
            found?.takeIf { target(it).isEnabled }
        }
    }

    private fun opposite(scroll: Int): Int =
        if (scroll == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = automation.rootInActiveWindow ?: return emptyList()
        val found = mutableListOf(root)
        var next = 0
        while (next < found.size) {
            val node = found[next++]
            for (index in 0 until node.childCount) node.getChild(index)?.let(found::add)
        }
        return found
    }

    private fun AccessibilityNodeInfo.says(text: String): Boolean =
        this.text?.toString() == text || contentDescription?.toString() == text

    /** Compose tells an element's test tag when it is asked for as extra data. */
    private fun AccessibilityNodeInfo.hasTag(tag: String): Boolean =
        TEST_TAG in availableExtraData &&
            refreshWithExtraData(TEST_TAG, Bundle()) &&
            extras.getCharSequence(TEST_TAG)?.toString() == tag

    /** The element a tap on [node] goes to: itself or the nearest one around it that takes clicks. */
    private fun target(node: AccessibilityNodeInfo): AccessibilityNodeInfo =
        generateSequence(node) { it.parent }.firstOrNull { it.isClickable } ?: node

    companion object {
        private const val WAIT_MS = 30_000L

        /** For what a browser does that may have to start first, and load a page. */
        const val BROWSER_MS = 120_000L
        private const val FRONT_MS = 3_000L
        private const val SCROLL_MS = 400L
        private const val POLL_MS = 100L
        private const val TEST_TAG = "androidx.compose.ui.semantics.testTag"
    }
}
