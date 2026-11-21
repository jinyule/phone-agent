package dev.phoneagent.eval.remote

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.mcp.McpException
import kotlinx.coroutines.runBlocking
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
