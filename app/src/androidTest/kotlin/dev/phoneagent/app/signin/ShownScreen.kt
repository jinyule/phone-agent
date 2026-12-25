package dev.phoneagent.app.signin

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.app.UiAutomation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The window in front as the user sees it, driven by what it shows: Compose answers no search by
 * text, so the nodes are walked. Every wait ends after [WAIT_MS] by failing with the texts shown.
 */
internal class ShownScreen(
    instrumentation: Instrumentation,
) {
    private val automation: UiAutomation =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val app = instrumentation.targetContext.packageName

    /** Whether the app's window is the one in front. */
    val showsApp: Boolean get() = automation.rootInActiveWindow?.packageName == app

    /** Waits until [text] is shown, exactly so, on an element that is enabled, and gives that element. */
    fun find(text: String): AccessibilityNodeInfo =
        await("\"$text\"") { nodes().firstOrNull { it.says(text) && target(it).isEnabled } }

    /** Waits until nothing shown says [text]. */
    fun gone(text: String) {
        await("no \"$text\"") { nodes().none { it.says(text) }.takeIf { it } }
    }

    /** Taps the element that says [text], once it is there and enabled. */
    fun tap(text: String) {
        val node = target(find(text))
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "\"$text\" took no click" }
    }

    /** Fills the only text field shown with [text]. */
    fun type(text: String) {
        val field = await("a text field") { nodes().singleOrNull { it.isEditable } }
        val arguments = Bundle()
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) { "the field took no text" }
    }

    /** What the only text field shown holds. */
    fun typed(): String = await("a text field") { nodes().singleOrNull { it.isEditable } }.text?.toString().orEmpty()

    /** Goes back from the browser until the app is in front again. */
    fun backToApp() {
        await("the app in front") {
            if (!showsApp) automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            SystemClock.sleep(SETTLE_MS)
            showsApp.takeIf { it }
        }
    }

    /** Waits until something other than the app is in front. */
    fun awaitBrowser() {
        await("the browser in front") { (automation.rootInActiveWindow != null && !showsApp).takeIf { it } }
    }

    /** Waits until [get] gives something; [what] names it when it does not. */
    fun <T : Any> await(
        what: String,
        get: () -> T?,
    ): T {
        val end = SystemClock.elapsedRealtime() + WAIT_MS
        while (SystemClock.elapsedRealtime() < end) {
            get()?.let { return it }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("no $what within $WAIT_MS ms; shown: ${nodes().mapNotNull { it.text }}")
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

    /** The element a tap on [node] goes to: itself or the nearest one around it that takes clicks. */
    private fun target(node: AccessibilityNodeInfo): AccessibilityNodeInfo =
        generateSequence(node) { it.parent }.firstOrNull { it.isClickable } ?: node

    private companion object {
        const val WAIT_MS = 30_000L
        const val POLL_MS = 100L
        const val SETTLE_MS = 700L
    }
}
