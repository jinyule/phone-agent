package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.tool.ToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** A content block of a tool result. */
public sealed interface ContentBlock {
    /** The block as JSON. */
    public fun toJson(): JsonObject

    /**
     * Text.
     *
     * @property text the text.
     */
    public data class Text(
        val text: String,
    ) : ContentBlock {
        override fun toJson(): JsonObject =
            buildJsonObject {
                put("type", "text")
                put("text", text)
            }
    }

    /**
     * An image.
     *
     * @property data the bytes, base64.
     * @property mimeType `image/jpeg`, `image/png` or `image/webp`.
     */
    public data class Image(
        val data: String,
        val mimeType: String,
    ) : ContentBlock {
        override fun toJson(): JsonObject =
            buildJsonObject {
                put("type", "image")
                put("data", data)
                put("mimeType", mimeType)
            }
    }
}

/**
 * The result of `tools/call`, before the protocol revision adds its fields (`resultType`,
 * `serverInfo`).
 *
 * @property content what the caller reads.
 * @property isError whether the call failed.
 * @property meta the result's `_meta`: keys under [META_PREFIX].
 * @property structuredContent the same result as one JSON object, or `null` (left out): a
 *   task-level report, whose text content is this object serialized (2025-06-18 §Structured Content).
 */
public data class CallToolResult(
    val content: List<ContentBlock>,
    val isError: Boolean,
    val meta: JsonObject,
    val structuredContent: JsonObject? = null,
) {
    /** The result object. */
    public fun toJson(): JsonObject =
        buildJsonObject {
            put("content", buildJsonArray { content.forEach { add(it.toJson()) } })
            put("isError", isError)
            put("_meta", meta)
            structuredContent?.let { put("structuredContent", it) }
        }

    /** Projection of a recorded call (D11). */
    public companion object {
        /** Prefix of this server's `_meta` keys; its second label is neither `mcp` nor `modelcontextprotocol`. */
        public const val META_PREFIX: String = "dev.phoneagent/"

        /** `_meta` key of the call's `ToolStatus` name. */
        public const val STATUS: String = "${META_PREFIX}status"

        /** `_meta` key of the task id. */
        public const val TASK: String = "${META_PREFIX}task"

        /** `_meta` key of the call id. */
        public const val CALL: String = "${META_PREFIX}call"

        /**
         * `_meta` key of where the screen is in the result, when one of its texts shows a screen
         * (`ToolResult.SCREEN_PART`): an object of [SCREEN_SNAPSHOT], [SCREEN_PART] and
         * [SCREEN_FORM]. Absent when no text shows one. A client that keeps only the latest
         * screens cuts the text it names, and nothing else.
         */
        public const val SCREEN: String = "${META_PREFIX}screen"

        /** Key in [SCREEN] of the snapshot id (a string) of the page or diff shown; absent with a note. */
        public const val SCREEN_SNAPSHOT: String = "snapshot"

        /** Key in [SCREEN] of the index in `content` of the text that shows the screen. */
        public const val SCREEN_PART: String = "part"

        /** Key in [SCREEN] of what that text holds: `page`, `diff` or `note` (`ScreenForm.value`). */
        public const val SCREEN_FORM: String = "form"

        /**
         * What the caller of a phone tool gets for the call answered by [record], its `tool/result`
         * in task [taskId]: exactly the model view of that record (`ToolResult.toPart`, as
         * `deriveMessages` shows it), part for part and in order, with images read through [blobs]
         * and sent as base64. Whatever the loop did to the result reaches the caller unchanged: a
         * withheld screen stays a header without content, masked numbers stay masked, a frame that
         * was not shown is not there. `details` and `control` never leave the phone, but for where
         * the screen is ([SCREEN], from `ToolResult.SCREEN`, `SCREEN_PART` and `SCREEN_FORM`): the
         * index names the same text in `content` as in the record.
         *
         * `null` when an image's blob is missing: nothing else may stand in for it, since only
         * what the log holds may be shown (AGENTS §3.1).
         */
        public suspend fun of(
            record: ToolResultRecorded,
            taskId: TaskId,
            blobs: suspend (BlobRef) -> ByteArray?,
        ): CallToolResult? {
            val part = record.result.toPart(record.callId)
            val content =
                part.parts.map { item ->
                    if (item is Part.Image) {
                        val bytes = blobs(item.blob) ?: return null
                        ContentBlock.Image(Base64.getEncoder().encodeToString(bytes), item.mime)
                    } else {
                        ContentBlock.Text((item as Part.Text).text)
                    }
                }
            val meta =
                buildJsonObject {
                    put(STATUS, record.result.status.name)
                    put(TASK, taskId.value)
                    put(CALL, record.callId.value)
                    screenOf(record.result)?.let { put(SCREEN, it) }
                }
            return CallToolResult(content, part.isError, meta)
        }

        /** [SCREEN] of [result], or `null` when no text of it shows a screen. */
        private fun screenOf(result: ToolResult): JsonObject? {
            val details = result.details
            val form = result.screenForm
            return if (details == null || form == null) {
                null
            } else {
                buildJsonObject {
                    details[ToolResult.SCREEN]?.let { put(SCREEN_SNAPSHOT, it) }
                    put(SCREEN_PART, result.screenPart)
                    put(SCREEN_FORM, form.value)
                }
            }
        }
    }
}
