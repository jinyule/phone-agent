package dev.phoneagent.core.tool

/**
 * A screen as a tool result shows it: the [text] the model reads and its [form]. A tool puts
 * [text] into a [dev.phoneagent.core.model.Part.Text] of its own and names that part in
 * `details` ([ToolResult.SCREEN_PART], [ToolResult.SCREEN_FORM]), so projections can tell the
 * screen apart from the tool's own lines without reading the text.
 *
 * @property text the screen text, as [ScreenPresenter] gives it.
 * @property form whether [text] is a whole page, a diff or a note that no screen was read.
 */
public data class ScreenText(
    val text: String,
    val form: ScreenForm,
)

/**
 * What the screen part of a tool result holds. Written into `details` as [value]
 * ([ToolResult.SCREEN_FORM]): the values are part of the session log format.
 *
 * @property value the name in `details`.
 */
public enum class ScreenForm(
    public val value: String,
) {
    /**
     * A whole page, as [ScreenPresenter.page] gives it (folded to the budget), with elements new
     * since the earlier snapshot marked `+` after a big change. A withheld screen reads as a page.
     */
    PAGE("page"),

    /**
     * Only what changed since the screen the model last read: an element that is not listed keeps
     * its ref, line and place from the earlier pages, so this part depends on them.
     */
    DIFF("diff"),

    /** No screen: one line saying none was read after the action and the model should observe. */
    NOTE("note"),
    ;

    /** Lookup by [value]. */
    public companion object {
        /** The form written as [value], or `null` when no form is. */
        public fun of(value: String): ScreenForm? = entries.firstOrNull { it.value == value }
    }
}
