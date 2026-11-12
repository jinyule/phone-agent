package dev.phoneagent.core.tool

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ToolCallTest {
    private val id = ToolCallId("c1")

    @Test
    fun `calls carry a reason outside args and a valid name`() {
        val call =
            ToolCall(
                id,
                TaskId("t"),
                SessionId("s"),
                "phone_tap",
                JsonObject(mapOf("ref" to JsonPrimitive("e1"))),
                "tap",
            )
        assertEquals(call, Json.decodeFromString<ToolCall>(Json.encodeToString(call)))
        assertThrows<IllegalArgumentException> { call.copy(reason = " ") }
        assertThrows<IllegalArgumentException> { call.copy(name = "phone tap") }
        assertThrows<IllegalArgumentException> { call.copy(args = JsonObject(mapOf("reason" to JsonPrimitive("x")))) }
    }

    @Test
    fun `results become model parts and only OK is not an error`() {
        val image = Part.Image(BlobRef("d".repeat(64)), "image/jpeg", 1, 1)
        val ok = ToolResult(ToolStatus.OK, listOf(Part.Text("done"), image))
        assertEquals(Part.ToolResult(id, ok.content, isError = false), ok.toPart(id))
        ToolStatus.entries.filter { it != ToolStatus.OK }.forEach {
            assertEquals(true, ToolResult.failure(it, "no").toPart(id).isError, it.name)
        }
        assertThrows<IllegalArgumentException> { ToolResult.failure(ToolStatus.OK, "no") }
        assertThrows<IllegalArgumentException> { ToolResult(ToolStatus.OK, listOf(Part.ToolCall(id, "x", "{}"))) }
        assertEquals(ok, Json.decodeFromString<ToolResult>(Json.encodeToString(ok)))
    }

    @Test
    fun `a screen part is a text of the content with a known form, and the screen id goes with a page or a diff`() {
        val image = Part.Image(BlobRef("d".repeat(64)), "image/jpeg", 1, 1)
        val content = listOf(Part.Text("已点击。"), Part.Text("screen s2"), image)

        fun result(vararg entries: Pair<String, JsonElement>) =
            ToolResult(ToolStatus.OK, content, JsonObject(entries.toMap()))
        val s2 = ToolResult.SCREEN to JsonPrimitive("s2")

        fun part(index: JsonElement) = ToolResult.SCREEN_PART to index

        fun form(value: String) = ToolResult.SCREEN_FORM to JsonPrimitive(value)
        val cases =
            listOf(
                "page" to { result(s2, part(JsonPrimitive(1)), form("page")) },
                "diff" to { result(s2, part(JsonPrimitive(1)), form("diff")) },
                "note" to { result(part(JsonPrimitive(1)), form("note")) },
                "the first text" to { result(s2, part(JsonPrimitive(0)), form("page")) },
                "no screen part" to { result(s2) },
                "a part without a form" to { result(s2, part(JsonPrimitive(1))) },
                "a form without a part" to { result(s2, form("page")) },
                "a part past the end" to { result(s2, part(JsonPrimitive(3)), form("page")) },
                "a negative part" to { result(s2, part(JsonPrimitive(-1)), form("page")) },
                "a part on the image" to { result(s2, part(JsonPrimitive(2)), form("page")) },
                "a part as a string" to { result(s2, part(JsonPrimitive("1")), form("page")) },
                "a part that is not whole" to { result(s2, part(JsonPrimitive(1.5)), form("page")) },
                "a null part" to { result(s2, part(JsonNull), form("page")) },
                "an unknown form" to { result(s2, part(JsonPrimitive(1)), form("full")) },
                "a form by its constant name" to { result(s2, part(JsonPrimitive(1)), form("PAGE")) },
                "a form that is not a string" to {
                    result(s2, part(JsonPrimitive(1)), ToolResult.SCREEN_FORM to JsonPrimitive(1))
                },
                "a page without the screen id" to { result(part(JsonPrimitive(1)), form("page")) },
                "a diff without the screen id" to { result(part(JsonPrimitive(1)), form("diff")) },
                "a note with a screen id" to { result(s2, part(JsonPrimitive(1)), form("note")) },
            )
        val accepted = cases.filter { (_, make) -> runCatching(make).isSuccess }.map { it.first }
        assertEquals(listOf("page", "diff", "note", "the first text", "no screen part"), accepted)

        val diff = result(s2, part(JsonPrimitive(1)), form("diff"))
        assertEquals(1 to ScreenForm.DIFF, diff.screenPart to diff.screenForm)
        assertEquals(
            0 to ScreenForm.PAGE,
            result(s2, part(JsonPrimitive(0)), form("page")).let {
                it.screenPart to
                    it.screenForm
            },
        )
        assertEquals(null to null, result(s2).let { it.screenPart to it.screenForm })
        assertEquals(null to null, ToolResult.ok("x").let { it.screenPart to it.screenForm })
        assertEquals(
            diff.details,
            buildJsonObject {
                put(ToolResult.SCREEN, "s2")
                putScreenPart(1, ScreenForm.DIFF)
            },
        )
        assertEquals(diff, Json.decodeFromString<ToolResult>(Json.encodeToString(diff)))
        val onTheImage = Json.encodeToString(diff).replace(""""screenPart":1""", """"screenPart":2""")
        assertThrows<IllegalArgumentException> { Json.decodeFromString<ToolResult>(onTheImage) }
        assertEquals(listOf("page", "diff", "note"), ScreenForm.entries.map { it.value })
        assertEquals(ScreenForm.entries, ScreenForm.entries.map { ScreenForm.of(it.value) })
        assertNull(ScreenForm.of("PAGE"))
    }

    @Test
    fun `a result may end the turn, and only a successful one`() {
        val end = ToolControl.EndTurn(EndReason.BLOCKED, "需要登录，已交还给用户")
        val result = ToolResult(ToolStatus.OK, listOf(Part.Text("ended")), control = end)
        assertEquals(
            """{"status":"OK","content":[{"type":"text","text":"ended"}],"control":""" +
                """{"type":"end_turn","reason":"BLOCKED","summary":"需要登录，已交还给用户"}}""",
            Json.encodeToString(result),
        )
        assertEquals(result, Json.decodeFromString<ToolResult>(Json.encodeToString(result)))
        assertEquals(null, ToolResult.ok("x").control)
        assertEquals(
            ToolResult.ok("x"),
            Json.decodeFromString<ToolResult>("""{"status":"OK","content":[{"type":"text","text":"x"}]}"""),
        )
        assertThrows<IllegalArgumentException> {
            ToolResult(ToolStatus.ERROR, listOf(Part.Text("failed")), control = end)
        }
        assertThrows<IllegalArgumentException> { ToolControl.EndTurn(EndReason.OTHER, " ") }
        assertEquals(
            listOf("IMPOSSIBLE", "BLOCKED", "USER_STOPPED", "OTHER"),
            EndReason.entries.map { it.name },
        )
    }
}
