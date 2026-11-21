package dev.phoneagent.core.protocol

import dev.phoneagent.core.tool.ToolArguments
import dev.phoneagent.core.tool.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TaskToolsTest {
    private val listed = TaskTools.listed(ClientConfig()).associateBy { it.def.name }

    @Test
    fun `the four tools are listed in order, and they are the names`() {
        val names = TaskTools.listed(ClientConfig()).map { it.def.name }
        assertEquals(listOf("task_run", "task_status", "task_wait", "task_cancel"), names)
        assertEquals(names.toSet(), TaskTools.names)
    }

    @Test
    fun `every schema is one the registry accepts, with no reason`() {
        for (config in listOf(ClientConfig(), ClientConfig(maxWaitMs = 1_000), ClientConfig(maxWaitMs = 300_000))) {
            for (tool in TaskTools.listed(config)) {
                assertEquals(emptyList<String>(), ToolSchema.problems(tool.def.parameters), tool.def.name)
                assertTrue("reason" !in properties(tool), tool.def.name)
            }
        }
    }

    @Test
    fun `task_run takes a prompt of 1 to 4000 code points`() {
        val run = schemaOf(TaskTools.RUN)
        assertProblems(run, """{}""")
        assertProblems(run, """{"prompt":""}""")
        assertProblems(run, """{"prompt":1}""")
        assertFits(run, """{"prompt":"a"}""")
        assertFits(run, """{"prompt":"${"字".repeat(4000)}"}""")
        assertProblems(run, """{"prompt":"${"字".repeat(4001)}"}""")
        // Code points, not UTF-16 units: 4000 characters outside the BMP still fit.
        assertFits(run, """{"prompt":"${"😀".repeat(4000)}"}""")
        assertProblems(run, """{"prompt":"${"😀".repeat(4001)}"}""")
    }

    @Test
    fun `task_run takes an optional unattended flag and a maxSteps of 1 to 1000, nothing else`() {
        val run = schemaOf(TaskTools.RUN)
        assertFits(run, """{"prompt":"a","unattended":true}""")
        assertFits(run, """{"prompt":"a","unattended":false}""")
        assertProblems(run, """{"prompt":"a","unattended":"true"}""")
        assertProblems(run, """{"prompt":"a","maxSteps":0}""")
        assertFits(run, """{"prompt":"a","maxSteps":1}""")
        assertFits(run, """{"prompt":"a","maxSteps":1000}""")
        assertProblems(run, """{"prompt":"a","maxSteps":1001}""")
        assertProblems(run, """{"prompt":"a","maxSteps":1.5}""")
        assertProblems(run, """{"prompt":"a","reason":"x"}""")
        assertEquals(listOf("prompt", "unattended", "maxSteps"), properties(listed.getValue(TaskTools.RUN)).toList())
    }

    @Test
    fun `task_status and task_cancel take a task id of 1 to 256 code points, nothing else`() {
        for (name in listOf(TaskTools.STATUS, TaskTools.CANCEL)) {
            val schema = schemaOf(name)
            assertProblems(schema, """{}""", name)
            assertProblems(schema, """{"taskId":""}""", name)
            assertProblems(schema, """{"taskId":7}""", name)
            assertFits(schema, """{"taskId":"t"}""", name)
            assertFits(schema, """{"taskId":"${"t".repeat(256)}"}""", name)
            assertProblems(schema, """{"taskId":"${"t".repeat(257)}"}""", name)
            assertProblems(schema, """{"taskId":"t","timeoutMs":1000}""", name)
        }
    }

    @Test
    fun `task_wait takes a timeout from 1 second up to the configured longest wait`() {
        val wait = schemaOf(TaskTools.WAIT)
        assertProblems(wait, """{"timeoutMs":1000}""")
        assertFits(wait, """{"taskId":"t"}""")
        assertProblems(wait, """{"taskId":"t","timeoutMs":999}""")
        assertFits(wait, """{"taskId":"t","timeoutMs":1000}""")
        assertFits(wait, """{"taskId":"t","timeoutMs":60000}""")
        assertProblems(wait, """{"taskId":"t","timeoutMs":60001}""")
        assertProblems(wait, """{"taskId":"t","timeoutMs":1000,"x":1}""")
        val longer = TaskTools.listed(ClientConfig(maxWaitMs = 120_000)).single { it.def.name == TaskTools.WAIT }
        assertFits(longer.def.parameters, """{"taskId":"t","timeoutMs":120000}""")
        assertProblems(longer.def.parameters, """{"taskId":"t","timeoutMs":120001}""")
    }

    @Test
    fun `task_wait waits 30 seconds by default, or the longest wait when that is shorter`() {
        assertEquals(30_000, TaskTools.defaultWaitMs(ClientConfig()))
        assertEquals(30_000, TaskTools.defaultWaitMs(ClientConfig(maxWaitMs = 30_000)))
        assertEquals(29_999, TaskTools.defaultWaitMs(ClientConfig(maxWaitMs = 29_999)))
        val short = TaskTools.listed(ClientConfig(maxWaitMs = 5_000)).single { it.def.name == TaskTools.WAIT }
        val timeout =
            short.def.parameters
                .getValue("properties")
                .jsonObject
                .getValue("timeoutMs")
                .jsonObject
        assertEquals(JsonPrimitive("最多等多久（毫秒）。默认 5000。"), timeout["description"])
        assertTrue("timeoutMs 最多 5000，默认 5000；" in short.def.description, short.def.description)
    }

    @Test
    fun `hints - task_run acts, status and wait only read, cancel stops and may be repeated`() {
        fun hints(name: String) = listed.getValue(name).annotations.toJson()
        assertEquals(
            Json.parseToJsonElement(
                """{"readOnlyHint":false,"destructiveHint":true,"idempotentHint":false,"openWorldHint":true}""",
            ),
            hints(TaskTools.RUN),
        )
        val reads = Json.parseToJsonElement("""{"readOnlyHint":true,"openWorldHint":false}""")
        assertEquals(reads, hints(TaskTools.STATUS))
        assertEquals(reads, hints(TaskTools.WAIT))
        assertEquals(
            Json.parseToJsonElement(
                """{"readOnlyHint":false,"destructiveHint":true,"idempotentHint":true,"openWorldHint":false}""",
            ),
            hints(TaskTools.CANCEL),
        )
    }

    @Test
    fun `the longest wait is configured within 1 second and 5 minutes`() {
        assertEquals(60_000, ClientConfig().maxWaitMs)
        ClientConfig(maxWaitMs = 1_000)
        ClientConfig(maxWaitMs = 300_000)
        for (bad in listOf(999L, 300_001L)) {
            val failure = assertThrows<IllegalArgumentException> { ClientConfig(maxWaitMs = bad) }
            assertEquals("maxWaitMs must be in 1000..300000, got $bad", failure.message)
        }
    }

    private fun schemaOf(name: String): JsonObject = listed.getValue(name).def.parameters

    private fun properties(tool: McpTool): Set<String> =
        tool.def.parameters
            .getValue("properties")
            .jsonObject.keys

    private fun assertFits(
        schema: JsonObject,
        arguments: String,
        label: String = arguments,
    ) {
        assertEquals(emptyList<String>(), ToolArguments.problems(schema, Json.parseToJsonElement(arguments)), label)
    }

    private fun assertProblems(
        schema: JsonObject,
        arguments: String,
        label: String = arguments,
    ) {
        val problems = ToolArguments.problems(schema, Json.parseToJsonElement(arguments))
        assertTrue(problems.isNotEmpty(), "$label: $arguments")
    }
}
