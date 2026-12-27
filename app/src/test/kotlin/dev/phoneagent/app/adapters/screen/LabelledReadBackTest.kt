package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.TextEntry.Level
import dev.phoneagent.app.adapters.screen.TextEntry.Result
import dev.phoneagent.app.adapters.screen.TextEntry.Sent
import dev.phoneagent.app.adapters.screen.TextEntry.Shown
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

private const val TYPED = "测试-王五"
private const val LABELLED = "测试-王五, Name"

/**
 * Reading a field back whose app reports the text with the field's label after it, as Contacts
 * does ("Bob, Name"): the label is left out only when the node was empty and showed that label as
 * its hint before, and says now, by its description and its cursor, that the ending is not text of
 * the field. Anything else is read as it is, and is not the text that was asked for.
 */
@RunWith(AndroidJUnit4::class)
class LabelledReadBackTest {
    /** An empty field showing its hint "Name", as Contacts reports one. */
    private fun empty(setup: AccessibilityNodeInfo.() -> Unit = {}): AccessibilityNodeInfo =
        node("android.widget.EditText", Rect(0, 200, 1000, 300)) {
            isEditable = true
            text = "Name"
            contentDescription = "Name"
            hintText = "Name"
            isShowingHintText = true
            setup()
        }

    /** What the app reports once text went in. */
    private fun AccessibilityNodeInfo.report(
        shown: String,
        described: String? = shown,
        cursor: IntRange = TYPED.length..TYPED.length,
    ) {
        text = shown
        contentDescription = described
        hintText = null
        isShowingHintText = false
        setTextSelection(cursor.first, cursor.last)
    }

    /** What typing [request] into [field] gives when its app then makes it [report]. */
    private fun typed(
        field: AccessibilityNodeInfo = empty(),
        request: String = TYPED,
        report: AccessibilityNodeInfo.() -> Unit,
    ): Result {
        var result: Result? = null
        runTest {
            val before = TextEntry.read(field) as Shown.Text
            val label = FieldLabel.of(field)
            val level = Level.SET_TEXT to TextEntry.Attempt { Sent.Delivered.also { field.report() } }
            val asked = TextEntry.Request(request, append = false, before = before.text)
            result = TextEntry.enter(asked, field.isPassword, listOf(level)) { TextEntry.read(field, label) }
        }
        return checkNotNull(result)
    }

    private val entered = Result.Entered(Level.SET_TEXT, confirmed = true)

    private fun mismatch(shown: String) = Result.Mismatch(Level.SET_TEXT, shown)

    @Test
    fun theLabelAfterTheTextIsNotTakenForText() {
        assertEquals(entered, typed { report(LABELLED) })
    }

    @Test
    fun anEndingThatMayBeTextIsReadAsText() {
        val longer = "测试-王五, Phone"
        val whole = LABELLED.length
        val seen =
            mapOf(
                "no hint shown before" to typed(empty { isShowingHintText = false }) { report(LABELLED) },
                "no hint before" to typed(empty { hintText = null }) { report(LABELLED) },
                "another ending than the hint" to typed { report(longer) },
                "another separator" to typed { report("测试-王五; Name") },
                "no description" to typed { report(LABELLED, described = null) },
                "another description" to typed { report(LABELLED, described = "Name") },
                "cursor at the end" to typed { report(LABELLED, cursor = whole..whole) },
                "the ending selected" to typed { report(LABELLED, cursor = TYPED.length..whole) },
                "selected back to the start" to typed { report(LABELLED, cursor = 0..TYPED.length) },
                "no cursor" to typed { report(LABELLED, cursor = -1..-1) },
            )

        val expected =
            seen.mapValues { (case, _) ->
                when (case) {
                    "another ending than the hint" -> mismatch(longer)
                    "another separator" -> mismatch("测试-王五; Name")
                    else -> mismatch(LABELLED)
                }
            }
        assertEquals(expected, seen)
    }

    @Test
    fun whatIsLeftStillHasToBeTheRequest() {
        assertEquals(mismatch("测试-王五"), typed(request = "测试-王") { report(LABELLED) })
        assertEquals(mismatch("测试-王五"), typed(request = "王五") { report(LABELLED) })
        assertEquals("only one ending goes", mismatch(LABELLED), typed { twice() })
    }

    /** The label twice after the text, the cursor before the second. */
    private fun AccessibilityNodeInfo.twice() = report("$LABELLED, Name", cursor = LABELLED.length..LABELLED.length)

    @Test
    fun aHintOfSpacesOrOfAPasswordIsNoLabel() {
        assertEquals("Name", FieldLabel.of(empty()))
        assertEquals("of spaces", null, FieldLabel.of(empty { hintText = " " }))
        assertEquals("of a password", null, FieldLabel.of(empty { isPassword = true }))
    }

    @Test
    fun aPasswordFieldsMaskIsReadAsItIs() {
        val field = empty()
        field.isPassword = true
        field.report("••••, Name", cursor = 4..4)

        assertEquals(Shown.Text("••••, Name"), TextEntry.read(field, label = "Name"))
    }
}
