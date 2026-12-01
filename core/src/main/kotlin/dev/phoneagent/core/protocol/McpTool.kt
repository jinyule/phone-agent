package dev.phoneagent.core.protocol

import dev.phoneagent.core.model.ToolDef
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.Tool
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A tool as `tools/list` shows it: [def] exactly as the model in the app sees it (name,
 * description, and the parameters as `inputSchema`, JSON Schema 2020-12 by default), with
 * [annotations]. Nothing is described twice: the same definition serves both paths.
 *
 * @property def the definition.
 * @property annotations behaviour hints; clients treat them as untrusted, so they guard nothing.
 */
public data class McpTool(
    val def: ToolDef,
    val annotations: ToolAnnotations,
) {
    /** The `Tool` object of `tools/list`. */
    public fun toJson(): JsonObject =
        buildJsonObject {
            put("name", def.name)
            put("description", def.description)
            put("inputSchema", def.parameters)
            put("annotations", annotations.toJson())
        }

    /** Construction. */
    public companion object {
        /**
         * [tool] with hints derived from its risk class, except `hand_to_user`: its class is READ
         * (the policy's view: it changes nothing in an app), but it moves the task onto the user's
         * screen and interrupts them, so it gets [ToolAnnotations.INTERRUPTS_USER]. A client may
         * call a read-only tool without asking its user; this one it should not.
         */
        public fun of(tool: Tool): McpTool =
            McpTool(
                tool.def,
                if (tool.def.name == HAND_TO_USER) ToolAnnotations.INTERRUPTS_USER else ToolAnnotations.of(tool.risk),
            )
    }
}

private const val HAND_TO_USER = "hand_to_user"

/**
 * MCP tool annotations. [destructive] and [idempotent] mean something only for a tool that is not
 * [readOnly]; they are left out of the JSON when `null`.
 *
 * @property readOnly `readOnlyHint`.
 * @property destructive `destructiveHint`, or `null`.
 * @property idempotent `idempotentHint`, or `null`.
 * @property openWorld `openWorldHint`.
 */
public data class ToolAnnotations(
    val readOnly: Boolean,
    val destructive: Boolean?,
    val idempotent: Boolean?,
    val openWorld: Boolean,
) {
    /** The `annotations` object. */
    public fun toJson(): JsonObject =
        buildJsonObject {
            put("readOnlyHint", readOnly)
            if (destructive != null) put("destructiveHint", destructive)
            if (idempotent != null) put("idempotentHint", idempotent)
            put("openWorldHint", openWorld)
        }

    /** Construction. */
    public companion object {
        /**
         * Hints for a tool that changes nothing in an app but takes the screen from the user: not
         * read-only, not destructive, not idempotent (a second call interrupts again).
         */
        public val INTERRUPTS_USER: ToolAnnotations =
            ToolAnnotations(readOnly = false, destructive = false, idempotent = false, openWorld = true)

        /**
         * Hints for a tool of [risk]. Every tool acts on a phone full of other apps, so all are
         * open-world. A tool that only reads is read-only; any other may change what it touches
         * and is not safe to repeat, so it is marked destructive and not idempotent.
         */
        public fun of(risk: RiskClass): ToolAnnotations =
            when (risk) {
                RiskClass.READ -> {
                    ToolAnnotations(readOnly = true, destructive = null, idempotent = null, openWorld = true)
                }

                RiskClass.WRITE,
                RiskClass.OUTWARD,
                RiskClass.SPEND,
                RiskClass.SETUP,
                -> {
                    ToolAnnotations(readOnly = false, destructive = true, idempotent = false, openWorld = true)
                }
            }
    }
}
