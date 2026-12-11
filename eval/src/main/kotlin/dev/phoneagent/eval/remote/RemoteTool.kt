package dev.phoneagent.eval.remote

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolContext
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.mcp.McpClient
import dev.phoneagent.eval.mcp.McpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

/**
 * What the remote tools of one mode A run met: the phone's task their calls ran in, and the first
 * exchange that failed. A failure ends the run (the runner stops the computer's loop and the run
 * does not count): the tool that met it waits to be cancelled, so the model never sees a result
 * the phone did not give.
 */
internal class RemoteRun {
    private val failed = CompletableDeferred<IOException>()
    private val task = AtomicReference<String?>(null)

    /** Completes with the first exchange that failed. */
    val failure: Deferred<IOException> get() = failed

    /** The phone's task, from the first result; `null` until a call answered. */
    val phoneTask: String? get() = task.get()

    /** Records that a result came from the phone's task [id]: every result of a run comes from the first one's. */
    fun answeredIn(id: String) {
        if (!task.compareAndSet(null, id) && task.get() != id) {
            throw McpException("a result came from the phone's task $id, not ${task.get()}")
        }
    }

    /** Records [failure], unless one came first. */
    fun fail(failure: IOException) {
        failed.complete(failure)
    }
}

/**
 * A phone tool in the computer's loop: [local]'s definition, group, risk and cards,
 * as this checkout builds them (the tool list was checked to match, [RemoteTools]); executing it
 * is a `tools/call` of the same name on the phone, the call's reason put back among its arguments.
 *
 * Its timeout is [local]'s plus the phone's wait for the user ([waitForUserMs]) and a margin: the
 * call returns only after the phone's own timeout, which leaves out the time a confirmation or a
 * handoff waits there. The result is the phone's ([restored]): its status from
 * `_meta.dev.phoneagent/status`, its content as sent, images stored as blobs of this log, the
 * phone's task and call in `details`, with where its screen is. An exchange that fails or does not
 * hold together is told to [run] and never reaches the model (see [RemoteRun]).
 */
internal class RemoteTool(
    private val local: Tool,
    private val client: McpClient,
    private val run: RemoteRun,
    waitForUserMs: Long = ClientConfig.DEFAULT_WAIT_FOR_USER_MS,
) : Tool by local {
    override val timeoutMs: Long = local.timeoutMs + waitForUserMs + MARGIN_MS

    override suspend fun execute(
        call: ToolCall,
        ctx: ToolContext,
    ): ToolResult {
        val arguments = JsonObject(call.args + (ToolCall.REASON to JsonPrimitive(call.reason)))
        try {
            return restored(client.call(local.def.name, arguments), run, ctx::storeBlob)
        } catch (failed: IOException) {
            run.fail(failed)
            awaitCancellation()
        }
    }
}

/**
 * [result] as the computer's log records it: the status the phone recorded, which must agree with
 * `isError`; the text as sent; each image decoded and stored by [store]; `details` naming the
 * phone's task and call, and where the screen is when `_meta` says it ([screenIn]). Anything missing or
 * inconsistent is an [McpException].
 */
internal suspend fun restored(
    result: CallToolResult,
    run: RemoteRun,
    store: suspend (ByteArray) -> BlobRef,
): ToolResult {
    val name = result.meta[CallToolResult.STATUS].text() ?: broken("the result has no status")
    val status = ToolStatus.entries.firstOrNull { it.name == name } ?: broken("the result has the unknown status $name")
    if (result.isError !=
        (status != ToolStatus.OK)
    ) {
        broken("the result's isError ${result.isError} disagrees with $name")
    }
    val task = result.meta[CallToolResult.TASK].text() ?: broken("the result names no phone task")
    val call = result.meta[CallToolResult.CALL].text() ?: broken("the result names no phone call")
    run.answeredIn(task)
    val content =
        result.content.map { block ->
            when (block) {
                is ContentBlock.Text -> Part.Text(block.text)
                is ContentBlock.Image -> image(block, store)
            }
        }
    val screen = result.meta[CallToolResult.SCREEN]?.let { screenIn(it, content) }
    val details =
        buildJsonObject {
            put(PHONE_TASK, task)
            put(PHONE_CALL, call)
            screen?.let {
                it.snapshot?.let { snapshot -> put(ToolResult.SCREEN, snapshot) }
                put(ToolResult.SCREEN_PART, it.part)
                put(ToolResult.SCREEN_FORM, it.form.value)
            }
        }
    return ToolResult(status, content, details)
}

/** Where a result's screen is: the text at [part] of its content, holding [form], of [snapshot]. */
private class Screen(
    val snapshot: String?,
    val part: Int,
    val form: ScreenForm,
)

/**
 * The screen [meta] (`_meta.dev.phoneagent/screen`) places in [content], as core's result requires
 * it: the index of a text, a form core knows, and a snapshot id with a page or a diff and none with
 * a note. Anything else is an [McpException] that quotes none of the result.
 */
private fun screenIn(
    meta: JsonElement,
    content: List<Part>,
): Screen {
    val screen = meta as? JsonObject ?: broken("the result's screen is not an object")
    val part =
        (screen[CallToolResult.SCREEN_PART] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?: broken("the result's screen names no part")
    if (content.getOrNull(part) !is Part.Text) broken("the result's screen part $part is not a text of it")
    val form =
        screen[CallToolResult.SCREEN_FORM].text()?.let(ScreenForm::of)
            ?: broken("the result's screen holds no form the computer knows")
    val snapshot =
        screen[CallToolResult.SCREEN_SNAPSHOT]?.let {
            it.text()
                ?: broken("the result's screen snapshot is not a string")
        }
    if ((form == ScreenForm.NOTE) != (snapshot == null)) {
        broken("the result's screen has a snapshot with a note, or none with a page or a diff")
    }
    return Screen(snapshot, part, form)
}

private suspend fun image(
    block: ContentBlock.Image,
    store: suspend (ByteArray) -> BlobRef,
): Part.Image {
    if (block.mimeType !in Part.IMAGE_MIMES) broken("an image of type ${block.mimeType}")
    val bytes =
        try {
            Base64.getDecoder().decode(block.data)
        } catch (notBase64: IllegalArgumentException) {
            throw McpException("an image that is not base64", notBase64)
        }
    val size = sizeOf(bytes, block.mimeType) ?: broken("an image of type ${block.mimeType} whose size cannot be read")
    return Part.Image(store(bytes), block.mimeType, size.first, size.second)
}

/** The width and height in [bytes], an image of type [mime], or `null` when no reader of this JVM reads it. */
private fun sizeOf(
    bytes: ByteArray,
    mime: String,
): Pair<Int, Int>? {
    val reader = ImageIO.getImageReadersByMIMEType(mime).asSequence().firstOrNull() ?: return null
    return try {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            reader.input = input
            reader.getWidth(0) to reader.getHeight(0)
        }
    } catch (
        @Suppress("SwallowedException") unreadable: IOException, // The caller fails the exchange for it.
    ) {
        null
    } finally {
        reader.dispose()
    }
}

private fun broken(what: String): Nothing = throw McpException(what)

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Key in a remote result's `details` of the phone's task id. */
internal const val PHONE_TASK: String = "phoneTask"

/** Key in a remote result's `details` of the phone's call id. */
internal const val PHONE_CALL: String = "phoneCall"

/** Thirty seconds for the exchange itself, on top of the phone's timeouts. */
internal const val MARGIN_MS: Long = 30_000
