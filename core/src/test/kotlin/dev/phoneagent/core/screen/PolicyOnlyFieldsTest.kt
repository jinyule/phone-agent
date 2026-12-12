package dev.phoneagent.core.screen

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ListRow
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.snapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * The digests of cut texts ([ScreenSnapshot.cut]), the windows read in part
 * ([ScreenSnapshot.partialWindows]) and the lists and rows elements are in ([ScreenSnapshot.lists])
 * are for the policy alone: nothing the model reads shows them.
 */
class PolicyOnlyFieldsTest {
    private val formatter = ScreenFormatter(lexicon = Screens.LEXICON)
    private val analyzer = ScreenAnalyzer()
    private val digests = mapOf(ElementRef("e2") to CutText(name = "0f1e2d3c4b5a6978", value = "8796a5b4c3d2e1f0"))

    private val before =
        snapshot("s1", listOf(el("e1", ElementRole.BUTTON, "返回", box(0, 40, 80, 100), setOf(ElementState.CLICKABLE))))
    private val after =
        snapshot(
            "s2",
            before.elements + el("e2", ElementRole.TEXT, "确定要退出吗？", box(100, 400, 900, 450)),
        )

    private val rows = mapOf(ElementRef("e2") to listOf(ListRow(4, 5)))

    private fun ScreenSnapshot.marked() = copy(cut = digests, partialWindows = setOf(3), lists = rows)

    @Test
    fun `a page reads the same with and without them, at every detail and withheld`() {
        for (detail in SnapshotDetail.entries) {
            assertEquals(formatter.page(after, detail), formatter.page(after.marked(), detail), "$detail")
        }
        val withheld = after.copy(flags = setOf(ScreenFlag.WITHHELD))
        assertEquals(
            formatter.page(withheld, SnapshotDetail.BRIEF),
            formatter.page(withheld.marked(), SnapshotDetail.BRIEF),
        )
    }

    @Test
    fun `what an action's result says of its screen is the same with and without them`() {
        fun said(
            from: ScreenSnapshot,
            to: ScreenSnapshot,
        ) = formatter.afterAction(ActionOutcome(Status.Ok, Effect.CHANGED, to, analyzer.diff(from, to)), from.id)

        val plain = said(before, after)
        assertEquals(plain, said(before.marked(), after.marked()))
        assertEquals(plain, said(before, after.marked()))
        assertEquals(analyzer.diff(before, after), analyzer.diff(before.marked(), after.marked()))
        assertEquals(
            formatter.afterAction(ActionOutcome(Status.Ok, Effect.NEW_APP, after), null),
            formatter.afterAction(ActionOutcome(Status.Ok, Effect.NEW_APP, after.marked()), null),
        )
    }

    @Test
    fun `they are written only when there are some, and read back`() {
        val json = Json { encodeDefaults = true }
        val plain = json.encodeToJsonElement(serializer<ScreenSnapshot>(), after).jsonObject
        assertFalse("cut" in plain || "partialWindows" in plain || "lists" in plain)
        val marked = json.encodeToJsonElement(serializer<ScreenSnapshot>(), after.marked()).jsonObject
        val cut =
            JsonObject(
                mapOf(
                    "e2" to
                        JsonObject(
                            mapOf(
                                "name" to JsonPrimitive("0f1e2d3c4b5a6978"),
                                "value" to JsonPrimitive("8796a5b4c3d2e1f0"),
                            ),
                        ),
                ),
            )
        assertEquals(
            JsonObject(
                plain + ("cut" to cut) + ("partialWindows" to JsonArray(listOf(JsonPrimitive(3)))) +
                    ("lists" to Json.parseToJsonElement("""{"e2":[{"list":4,"row":5}]}""")),
            ),
            marked,
        )
        assertEquals(after.marked(), json.decodeFromJsonElement(serializer<ScreenSnapshot>(), marked))
        assertEquals(after, json.decodeFromJsonElement(serializer<ScreenSnapshot>(), plain))
    }
}
