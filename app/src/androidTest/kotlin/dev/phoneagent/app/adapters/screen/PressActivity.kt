package dev.phoneagent.app.adapters.screen

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import dev.phoneagent.app.test.R

/**
 * A page of the test APK for presses by ref: a clickable parent
 * (`press_parent`) holds a wrapper that takes nothing (`press_wrapper`), which holds a clickable
 * child (`press_child`) holding the text pressed (`press_label`, "Details"). Parent and child each
 * count their clicks and long clicks, whatever made them (an accessibility action or a touch), in
 * texts above them (`parent_clicks`, `parent_long_clicks`, `child_clicks`, `child_long_clicks`).
 *
 * Extras: [RUN], a text the page shows (`press_run`) to tell it from the page it replaced;
 * [CHILD_ENABLED] (default `true`); [CHILD_REFUSES], the child answers the accessibility click and
 * long click `false` without making them, as a view that takes only touches does; [NO_TAKERS],
 * neither parent nor child takes clicks, so that a press on the text is a touch at its center. A
 * new intent with [ENABLE_CHILD] `true` enables the child; one with [POPUP] shows a popup window
 * over the center of the text: [POPUP_BUTTON] holding a button, [POPUP_PLAIN] holding a view that
 * takes no click. The page counts touches that reach the text (`label_touches`), clicks of the
 * popup's button (`popup_clicks`) and the touches that go down on it (`popup_downs`), whether or
 * not they make a click, and touches of the plain popup (`popup_touches`). With [FIELD], a text
 * field (`press_field`) lies above the parent; a new intent with [KEYBOARD] focuses it and shows
 * the soft keyboard ([SHOW_KEYBOARD]) or hides the keyboard and clears its focus ([HIDE_KEYBOARD]).
 *
 * It runs in the test APK's own process, and the test APK carries no Kotlin standard library (the
 * app's is left out of it): nothing here calls into it, so no `lateinit`, no `listOf`, and
 * parameters of non-private functions nullable (no null checks generated), as in [FieldActivity].
 */
class PressActivity : Activity() {
    private var child: RefusingLayout? = null
    private var label: TextView? = null
    private var popup: PopupWindow? = null
    private var popupClicks: TextView? = null
    private var popupDowns: TextView? = null
    private var popupTouches: TextView? = null
    private var field: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val parentClicks = counter(R.id.parent_clicks)
        val parentLongClicks = counter(R.id.parent_long_clicks)
        val childClicks = counter(R.id.child_clicks)
        val childLongClicks = counter(R.id.child_long_clicks)
        val labelTouches = counter(R.id.label_touches)
        val popupClicks = counter(R.id.popup_clicks)
        val popupDowns = counter(R.id.popup_downs)
        val popupTouches = counter(R.id.popup_touches)
        this.popupClicks = popupClicks
        this.popupDowns = popupDowns
        this.popupTouches = popupTouches
        val takes = !intent.getBooleanExtra(NO_TAKERS, false)
        val run =
            TextView(this).apply {
                id = R.id.press_run
                text = intent.getStringExtra(RUN)
            }
        val label = label(labelTouches)
        this.label = label
        val child =
            RefusingLayout(this).apply {
                id = R.id.press_child
                gravity = Gravity.CENTER
                if (takes) counts(childClicks, childLongClicks)
                isEnabled = intent.getBooleanExtra(CHILD_ENABLED, true)
                refuses = intent.getBooleanExtra(CHILD_REFUSES, false)
                addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
        this.child = child
        val wrapper =
            FrameLayout(this).apply {
                id = R.id.press_wrapper
                setPadding(PADDING_PX, PADDING_PX, PADDING_PX, PADDING_PX)
                addView(child, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        val parent =
            LinearLayout(this).apply {
                id = R.id.press_parent
                setPadding(PADDING_PX, PADDING_PX, PADDING_PX, PADDING_PX)
                if (takes) counts(parentClicks, parentLongClicks)
                addView(wrapper, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        val counters =
            arrayOf(
                run,
                parentClicks,
                parentLongClicks,
                childClicks,
                childLongClicks,
                labelTouches,
                popupClicks,
                popupDowns,
                popupTouches,
            )
        val field = if (intent.getBooleanExtra(FIELD, false)) EditText(this).apply { id = R.id.press_field } else null
        this.field = field
        setContentView(page(counters, field, parent))
    }

    /** The text pressed, counting in [touches] the touches that reach it. */
    private fun label(touches: TextView): TextView =
        TextView(this).apply {
            id = R.id.press_label
            text = LABEL
            textSize = LABEL_SP
            // Counts the touch and lets it go on: the text takes no click itself.
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) bump(touches)
                false
            }
        }

    /** The page: [counters] one under the other, then [field] when there is one, then [parent]. */
    private fun page(
        counters: Array<TextView>,
        field: View?,
        parent: View,
    ): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Drawn edge to edge: kept clear of the status bar, or the reader leaves the counts under it out.
            fitsSystemWindows = true
            for (counter in counters) {
                addView(counter, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            if (field != null) addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(parent, LinearLayout.LayoutParams(MATCH_PARENT, BOX_PX))
        }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null && intent.getBooleanExtra(ENABLE_CHILD, false)) child?.isEnabled = true
        val kind = intent?.getIntExtra(POPUP, 0) ?: 0
        if (kind != 0) label?.post { showPopup(kind) }
        val asked = intent?.getIntExtra(KEYBOARD, 0) ?: 0
        if (asked != 0) field?.post { keyboard(asked == SHOW_KEYBOARD) }
    }

    /** Focuses the field and shows the soft keyboard when [show], else hides it and clears the focus. */
    private fun keyboard(show: Boolean) {
        val field = this.field ?: return
        val input = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (show) {
            field.requestFocus()
            input.showSoftInput(field, 0)
        } else {
            input.hideSoftInputFromWindow(field.windowToken, 0)
            field.clearFocus()
        }
    }

    override fun onDestroy() {
        popup?.dismiss()
        super.onDestroy()
    }

    /** Shows a popup window of [kind] over the center of the text. */
    private fun showPopup(kind: Int) {
        val label = this.label ?: return
        val content =
            if (kind == POPUP_BUTTON) {
                Button(this).apply {
                    id = R.id.popup_content
                    text = POPUP_TEXT
                    setOnClickListener {
                        val clicks = popupClicks
                        if (clicks != null) bump(clicks)
                    }
                    // Counts the touch and lets it go on to make the click.
                    setOnTouchListener { _, event ->
                        val downs = popupDowns
                        if (event.actionMasked == MotionEvent.ACTION_DOWN && downs != null) bump(downs)
                        false
                    }
                }
            } else {
                FrameLayout(this).apply {
                    id = R.id.popup_content
                    // Shown to accessibility although empty, so that the test sees the popup come.
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    setOnTouchListener { _, event ->
                        val touches = popupTouches
                        if (event.actionMasked == MotionEvent.ACTION_DOWN && touches != null) bump(touches)
                        true
                    }
                }
            }
        val at = IntArray(2)
        label.getLocationOnScreen(at)
        val x = at[0] + label.width / 2 - POPUP_PX / 2
        val y = at[1] + label.height / 2 - POPUP_PX / 2
        val window = PopupWindow(content, POPUP_PX, POPUP_PX)
        window.showAtLocation(label, Gravity.NO_GRAVITY, x, y)
        popup = window
    }

    /** Adds one to the count [counter] shows. */
    private fun bump(counter: TextView) {
        counter.text = "${counter.text.toString().toInt() + 1}"
    }

    private fun counter(viewId: Int): TextView =
        TextView(this).apply {
            id = viewId
            text = "0"
        }

    /** Makes this view take clicks and long clicks, counting them in [clicks] and [longClicks]. */
    private fun View.counts(
        clicks: TextView,
        longClicks: TextView,
    ) {
        setOnClickListener { bump(clicks) }
        setOnLongClickListener {
            bump(longClicks)
            true
        }
    }

    /** A layout that, when it [refuses], answers the accessibility click and long click `false` without making them. */
    private class RefusingLayout(
        context: Context?,
    ) : LinearLayout(context) {
        var refuses = false

        override fun performAccessibilityAction(
            action: Int,
            arguments: Bundle?,
        ): Boolean {
            val press =
                action == AccessibilityNodeInfo.ACTION_CLICK || action == AccessibilityNodeInfo.ACTION_LONG_CLICK
            return if (refuses && press) false else super.performAccessibilityAction(action, arguments)
        }
    }

    companion object {
        /** The text pressed. */
        const val LABEL: String = "Details"

        /** Boolean extra: the child is enabled when the page opens (default `true`). */
        const val CHILD_ENABLED: String = "childEnabled"

        /** Boolean extra: the child answers the accessibility click and long click `false`. */
        const val CHILD_REFUSES: String = "childRefuses"

        /** String extra: the text of `press_run`. */
        const val RUN: String = "run"

        /** Boolean extra of a new intent: enable the child. */
        const val ENABLE_CHILD: String = "enableChild"

        /** Boolean extra: neither parent nor child takes clicks. */
        const val NO_TAKERS: String = "noTakers"

        /** Int extra of a new intent: show a popup window over the text, [POPUP_BUTTON] or [POPUP_PLAIN]. */
        const val POPUP: String = "popup"

        /** [POPUP]: the popup holds a button. */
        const val POPUP_BUTTON: Int = 1

        /** [POPUP]: the popup holds a view that takes no click. */
        const val POPUP_PLAIN: Int = 2

        /** Boolean extra: the page has a text field above the parent. */
        const val FIELD: String = "field"

        /** Int extra of a new intent: [SHOW_KEYBOARD] or [HIDE_KEYBOARD] for the field. */
        const val KEYBOARD: String = "keyboard"

        /** [KEYBOARD]: focus the field and show the soft keyboard. */
        const val SHOW_KEYBOARD: Int = 1

        /** [KEYBOARD]: hide the soft keyboard and clear the field's focus. */
        const val HIDE_KEYBOARD: Int = 2

        /** The text of the popup's button. */
        const val POPUP_TEXT: String = "OK"

        private const val LABEL_SP = 20f
        private const val PADDING_PX = 48
        private const val BOX_PX = 900
        private const val POPUP_PX = 300
    }
}
