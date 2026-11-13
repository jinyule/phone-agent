package dev.phoneagent.core.protocol

import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class McpToolTest {
    @Test
    fun `a tool that only reads is read-only, with no other write hints`() {
        assertEquals(
            Json.parseToJsonElement("""{"readOnlyHint":true,"openWorldHint":true}"""),
            ToolAnnotations.of(RiskClass.READ).toJson(),
        )
    }

    @Test
    fun `every other risk class is destructive and not idempotent`() {
        val writing =
            Json.parseToJsonElement(
                """{"readOnlyHint":false,"destructiveHint":true,"idempotentHint":false,"openWorldHint":true}""",
            )
        val others = RiskClass.entries - RiskClass.READ
        assertEquals(listOf(RiskClass.WRITE, RiskClass.OUTWARD, RiskClass.SPEND, RiskClass.SETUP), others)
        for (risk in others) assertEquals(writing, ToolAnnotations.of(risk).toJson(), "$risk")
    }

    @Test
    fun `hand_to_user is neither read-only nor destructive, whatever its risk class`() {
        val interrupts =
            Json.parseToJsonElement(
                """{"readOnlyHint":false,"destructiveHint":false,"idempotentHint":false,"openWorldHint":true}""",
            )
        val handOff = FakeTool("hand_to_user", risk = RiskClass.READ)
        assertEquals(interrupts, McpTool.of(handOff).toJson()["annotations"])
        // The exception is by name: another READ tool keeps the read-only hints.
        val observe = FakeTool("phone_observe", risk = RiskClass.READ)
        assertEquals(ToolAnnotations.of(RiskClass.READ).toJson(), McpTool.of(observe).toJson()["annotations"])
    }

    @Test
    fun `the listed tool is the registry's definition unchanged`() {
        val tool = FakeTool("phone_tap", risk = RiskClass.WRITE)
        val listed = McpTool.of(tool).toJson()
        assertEquals(listOf("name", "description", "inputSchema", "annotations"), listed.keys.toList())
        assertEquals(tool.def.name, (listed["name"] as JsonPrimitive).content)
        assertEquals(tool.def.description, (listed["description"] as JsonPrimitive).content)
        assertEquals(tool.def.parameters, listed["inputSchema"])
        assertEquals(ToolAnnotations.of(RiskClass.WRITE).toJson(), listed["annotations"] as JsonObject)
    }
}
