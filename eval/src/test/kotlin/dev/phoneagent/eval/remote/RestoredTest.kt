package dev.phoneagent.eval.remote

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.mcp.McpException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import javax.imageio.ImageIO

/** A phone result as the computer's log records it. */
class RestoredTest {
    private val stored = mutableListOf<ByteArray>()
    private val store: suspend (ByteArray) -> BlobRef = { bytes ->
        stored += bytes
        BlobRef("0".repeat(63) + stored.size)
    }

    private fun meta(
        status: String? = "OK",
        task: String? = "pc-1",
        call: String? = "mcp-1",
    ): JsonObject =
        buildJsonObject {
            status?.let { put(CallToolResult.STATUS, it) }
            task?.let { put(CallToolResult.TASK, it) }
            call?.let { put(CallToolResult.CALL, it) }
        }

    private fun restore(
        result: CallToolResult,
        run: RemoteRun = RemoteRun(),
    ) = runBlocking { restored(result, run, store) }

    private fun broken(result: CallToolResult): String = "${assertThrows<McpException> { restore(result) }.message}"

    private fun png(
        width: Int,
        height: Int,
    ): ByteArray =
        ByteArrayOutputStream().use {
            ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", it)
            it.toByteArray()
        }

    @Test
    fun `the status is the phone's, from _meta, not from isError`() {
        val refused = restore(CallToolResult(listOf(ContentBlock.Text("不行")), true, meta("REFUSED")))
        assertEquals(ToolStatus.REFUSED, refused.status)
        assertEquals(listOf(Part.Text("不行")), refused.content)
        val timedOut = restore(CallToolResult(emptyList(), true, meta("TIMEOUT")))
        assertEquals(ToolStatus.TIMEOUT, timedOut.status)
    }

    @Test
    fun `an OK result is OK`() {
        assertEquals(ToolStatus.OK, restore(CallToolResult(emptyList(), false, meta("OK"))).status)
    }

    @Test
    fun `isError must agree with the status`() {
        assertTrue("disagrees" in broken(CallToolResult(emptyList(), true, meta("OK"))))
        assertTrue("disagrees" in broken(CallToolResult(emptyList(), false, meta("ERROR"))))
    }

    @Test
    fun `a result without its status, task or call, or with an unknown status, is broken`() {
        assertTrue("no status" in broken(CallToolResult(emptyList(), false, meta(status = null))))
        assertTrue("unknown status" in broken(CallToolResult(emptyList(), false, meta(status = "DONE"))))
        assertTrue("no phone task" in broken(CallToolResult(emptyList(), false, meta(task = null))))
        assertTrue("no phone call" in broken(CallToolResult(emptyList(), false, meta(call = null))))
        val numeric = JsonObject(meta() + (CallToolResult.STATUS to JsonPrimitive(1)))
        assertTrue("no status" in broken(CallToolResult(emptyList(), false, numeric)))
    }

    @Test
    fun `details name the phone's task and call, and nothing else`() {
        val result = restore(CallToolResult(emptyList(), false, meta(task = "pc-7", call = "mcp-3")))
        assertEquals(
            mapOf(PHONE_TASK to "pc-7", PHONE_CALL to "mcp-3"),
            result.details!!.mapValues {
                it.value.jsonPrimitive.content
            },
        )
        assertNull(result.screenPart)
    }

    /** A result of [texts] whose `_meta` says where its screen is: [screen], `null` for nowhere. */
    private fun shown(
        screen: JsonElement?,
        vararg texts: String,
    ): CallToolResult {
        val meta = JsonObject(meta() + listOfNotNull(screen?.let { CallToolResult.SCREEN to it }))
        return CallToolResult(texts.map(ContentBlock::Text), false, meta)
    }

    private fun screen(
        part: Any?,
        form: String?,
        snapshot: Any? = null,
    ): JsonObject =
        buildJsonObject {
            when (part) {
                is Int -> put(CallToolResult.SCREEN_PART, part)
                is String -> put(CallToolResult.SCREEN_PART, part)
                is Double -> put(CallToolResult.SCREEN_PART, part)
            }
            form?.let { put(CallToolResult.SCREEN_FORM, it) }
            when (snapshot) {
                is String -> put(CallToolResult.SCREEN_SNAPSHOT, snapshot)
                is Int -> put(CallToolResult.SCREEN_SNAPSHOT, snapshot)
            }
        }

    @Test
    fun `where the screen is comes back in details, as the phone's record has it`() {
        val page = restore(shown(screen(1, "page", "s-3"), "已点按", "【页面】设置"))
        assertEquals(listOf<Any?>(1, ScreenForm.PAGE), listOf(page.screenPart, page.screenForm))
        assertEquals("s-3", page.details!![ToolResult.SCREEN]!!.jsonPrimitive.content)
        assertEquals("pc-1", page.details!![PHONE_TASK]!!.jsonPrimitive.content)
        val diff = restore(shown(screen(0, "diff", "s-4"), "【变化】"))
        assertEquals(ScreenForm.DIFF, diff.screenForm)
        val note = restore(shown(screen(0, "note"), "屏幕没变"))
        assertEquals(listOf<Any?>(0, ScreenForm.NOTE), listOf(note.screenPart, note.screenForm))
        assertNull(note.details!![ToolResult.SCREEN])
        assertNull(restore(shown(null, "好")).screenForm)
    }

    @Test
    fun `a screen that does not fit the result is broken, without its text`() {
        val cells =
            listOf(
                JsonPrimitive("page"),
                screen(null, "page", "s-1"),
                screen("0", "page", "s-1"),
                screen(0.5, "page", "s-1"),
                screen(1, "page", "s-1"),
                screen(-1, "page", "s-1"),
                screen(0, null, "s-1"),
                screen(0, "frame", "s-1"),
                screen(0, "page"),
                screen(0, "note", "s-1"),
                screen(0, "page", 7),
            )
        for (cell in cells) {
            val message = broken(shown(cell, "【页面】秘密"))
            assertTrue("screen" in message, "$cell: $message")
            assertTrue("秘密" !in message, "$cell: $message")
        }
    }

    @Test
    fun `an image is stored as a blob of this log, with its size read from it`() {
        val bytes = png(3, 2)
        val image = ContentBlock.Image(Base64.getEncoder().encodeToString(bytes), "image/png")
        val result = restore(CallToolResult(listOf(ContentBlock.Text("截图"), image), false, meta()))
        val part = result.content[1] as Part.Image
        assertEquals(listOf(3, 2, "image/png"), listOf(part.width, part.height, part.mime))
        assertArrayEquals(bytes, stored.single())
        assertEquals(Part.Text("截图"), result.content[0])
    }

    @Test
    fun `an image that is not base64, of another type, or unreadable, is broken`() {
        val png = Base64.getEncoder().encodeToString(png(1, 1))
        assertTrue("not base64" in broken(CallToolResult(listOf(ContentBlock.Image("@@", "image/png")), false, meta())))
        assertTrue("image/gif" in broken(CallToolResult(listOf(ContentBlock.Image(png, "image/gif")), false, meta())))
        val garbage = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        assertTrue(
            "cannot be read" in broken(CallToolResult(listOf(ContentBlock.Image(garbage, "image/png")), false, meta())),
        )
        assertTrue(
            "cannot be read" in broken(CallToolResult(listOf(ContentBlock.Image(png, "image/webp")), false, meta())),
        )
        assertTrue(stored.isEmpty(), "nothing is stored")
    }

    @Test
    fun `every result of a run comes from one phone task`() {
        val run = RemoteRun()
        restore(CallToolResult(emptyList(), false, meta(task = "pc-1")), run)
        restore(CallToolResult(emptyList(), false, meta(task = "pc-1", call = "mcp-2")), run)
        assertEquals("pc-1", run.phoneTask)
        val other = assertThrows<McpException> { restore(CallToolResult(emptyList(), false, meta(task = "pc-2")), run) }
        assertTrue("pc-2" in "${other.message}")
        assertEquals("pc-1", run.phoneTask)
    }

    @Test
    fun `a run keeps its first failure`() {
        val run = RemoteRun()
        assertNull(run.phoneTask)
        val first = IOException("first")
        run.fail(first)
        run.fail(IOException("second"))
        assertEquals(first, runBlocking { run.failure.await() })
    }
}
