package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Base64

class CallToolResultTest {
    private val task = TaskId("task-1")
    private val call = ToolCallId("mcp-3")
    private val blob = BlobRef("a".repeat(64))
    private val png = byteArrayOf(1, 2, 3, 4)

    @Test
    fun `text and images go out part for part, in order, with the call's identity`() =
        runTest {
            val result =
                ToolResult(
                    ToolStatus.OK,
                    listOf(Part.Text("screen s4 · …"), Part.Image(blob, "image/png", 10, 20), Part.Text("提示")),
                    details = buildJsonObject { put(ToolResult.SCREEN, "s4") },
                )
            val projected =
                CallToolResult.of(ToolResultRecorded(call, "phone_observe", result), task) { ref ->
                    png.takeIf { ref == blob }
                }
            val expected =
                Json.parseToJsonElement(
                    """
                    {"content":[
                      {"type":"text","text":"screen s4 · …"},
                      {"type":"image","data":"${Base64.getEncoder().encodeToString(png)}","mimeType":"image/png"},
                      {"type":"text","text":"提示"}],
                     "isError":false,
                     "_meta":{"dev.phoneagent/status":"OK","dev.phoneagent/task":"task-1","dev.phoneagent/call":"mcp-3"}}
                    """.trimIndent(),
                )
            assertEquals(expected, projected!!.toJson())
        }

    @Test
    fun `the result is the model view of the record`() =
        runTest {
            for (status in ToolStatus.entries) {
                val text = "结果 $status"
                val result = if (status == ToolStatus.OK) ToolResult.ok(text) else ToolResult.failure(status, text)
                val record = ToolResultRecorded(call, "phone_tap", result)
                val projected = CallToolResult.of(record, task) { null }!!
                val view = result.toPart(call)
                assertEquals(view.isError, projected.isError, "$status")
                assertEquals(status != ToolStatus.OK, projected.isError, "$status")
                assertEquals(
                    view.parts.map { (it as Part.Text).text },
                    projected.content.map { (it as ContentBlock.Text).text },
                )
                assertEquals(status.name, projected.meta[CallToolResult.STATUS].toString().trim('"'))
            }
        }

    @Test
    fun `details never leave the phone, but for where the screen is`() =
        runTest {
            val result =
                ToolResult(
                    ToolStatus.OK,
                    listOf(Part.Text("screen s9 · …")),
                    details =
                        buildJsonObject {
                            put(ToolResult.SCREEN, "s9")
                            putScreenPart(0, ScreenForm.PAGE)
                            put("card", "secret detail")
                        },
                )
            val projected =
                CallToolResult.of(ToolResultRecorded(call, "phone_tap", result), task) { null }!!
            val json = projected.toJson().toString()
            assertEquals(false, "secret detail" in json || "card" in json, json)
            assertEquals(
                setOf(CallToolResult.STATUS, CallToolResult.TASK, CallToolResult.CALL, CallToolResult.SCREEN),
                projected.meta.keys,
            )
        }

    @Test
    fun `a page names its snapshot, the index of the text that shows it, and its form`() =
        runTest {
            val result =
                ToolResult(
                    ToolStatus.OK,
                    listOf(
                        Part.Text("已打开设置。"),
                        Part.Text("screen s4 · …"),
                        Part.Image(blob, "image/png", 10, 20),
                        Part.Text("提示"),
                    ),
                    details =
                        buildJsonObject {
                            put(ToolResult.SCREEN, "s4")
                            putScreenPart(1, ScreenForm.PAGE)
                        },
                )
            val projected = CallToolResult.of(ToolResultRecorded(call, "phone_launch", result), task) { png }!!
            assertEquals(
                Json.parseToJsonElement("""{"snapshot":"s4","part":1,"form":"page"}"""),
                projected.meta[CallToolResult.SCREEN],
            )
            assertEquals(ContentBlock.Text("screen s4 · …"), projected.content[1], "the same index in the content")
        }

    @Test
    fun `a diff names its snapshot, its text and its form`() =
        runTest {
            val result =
                ToolResult(
                    ToolStatus.OK,
                    listOf(Part.Text("screen s5 · 与 s4 相比"), Part.Text("已点击 @e2。")),
                    details =
                        buildJsonObject {
                            put(ToolResult.SCREEN, "s5")
                            putScreenPart(0, ScreenForm.DIFF)
                        },
                )
            val projected = CallToolResult.of(ToolResultRecorded(call, "phone_tap", result), task) { null }!!
            assertEquals(
                Json.parseToJsonElement("""{"snapshot":"s5","part":0,"form":"diff"}"""),
                projected.meta[CallToolResult.SCREEN],
            )
        }

    @Test
    fun `a note names its text and its form, and no snapshot`() =
        runTest {
            val result =
                ToolResult(
                    ToolStatus.OK,
                    listOf(Part.Text("已点击 @e2。"), Part.Text("（动作后没能读到屏幕）")),
                    details = buildJsonObject { putScreenPart(1, ScreenForm.NOTE) },
                )
            val projected = CallToolResult.of(ToolResultRecorded(call, "phone_tap", result), task) { null }!!
            assertEquals(
                Json.parseToJsonElement("""{"part":1,"form":"note"}"""),
                projected.meta[CallToolResult.SCREEN],
            )
        }

    @Test
    fun `a result no text of which shows a screen names none`() =
        runTest {
            val named = buildJsonObject { put(ToolResult.SCREEN, "s4") }
            for (details in listOf(null, buildJsonObject { put("outcome", "ok") }, named)) {
                val result = ToolResult(ToolStatus.OK, listOf(Part.Text("已点击。")), details = details)
                val projected = CallToolResult.of(ToolResultRecorded(call, "phone_tap", result), task) { null }!!
                assertNull(projected.meta[CallToolResult.SCREEN], "$details")
            }
        }

    @Test
    fun `the screen's names are the ones the client is told`() {
        assertEquals("dev.phoneagent/screen", CallToolResult.SCREEN)
        assertEquals("snapshot", CallToolResult.SCREEN_SNAPSHOT)
        assertEquals("part", CallToolResult.SCREEN_PART)
        assertEquals("form", CallToolResult.SCREEN_FORM)
    }

    @Test
    fun `a missing blob leaves no result at all`() =
        runTest {
            val result = ToolResult(ToolStatus.OK, listOf(Part.Text("a"), Part.Image(blob, "image/jpeg", 1, 1)))
            assertNull(CallToolResult.of(ToolResultRecorded(call, "phone_observe", result), task) { null })
        }
}
