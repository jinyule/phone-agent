package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assembleClient
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.McpExchanges.meta
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.Golden
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import dev.phoneagent.core.tools.SystemPrompt
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The MCP surface a model on the computer reads (prompt-surface/mcp/, see [Golden]): the
 * instructions, the tool list in both eras, and what the server answers to typical and malformed
 * requests. The tools and the instructions are the ones the product's assembly gives the server,
 * then the task-level tools (one `/mcp` serves both).
 */
class McpSurfaceTest {
    private val client = assembleClient(ProductConfig(setOf("dev.phoneagent"), setOf("PhoneAgent")))
    private val exposed = client.listed
    private val instructions = client.instructions
    private val dispatcher =
        McpDispatcher(exposed + TaskTools.listed(ClientConfig()), instructions, Implementation("phoneagent", "test"))

    @OptIn(ExperimentalSerializationApi::class)
    private val pretty =
        Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }

    @Test
    fun `the exposed tools are the phone group and hand_to_user, in manifest order`() {
        assertEquals(
            listOf(
                "phone_observe",
                "phone_apps",
                "phone_wait",
                "phone_tap",
                "phone_type",
                "phone_scroll",
                "phone_swipe",
                "phone_key",
                "phone_launch",
                "phone_intent",
                "hand_to_user",
            ),
            exposed.map { it.def.name },
        )
    }

    @Test
    fun `the tool list is the exposed tools, then the task-level tools`() {
        val outcome = dispatcher.handle(McpPost("2025-11-25", null, null, McpExchanges.body("tools/list", null)))
        val names =
            Json
                .parseToJsonElement((outcome as McpOutcome.Reply).body)
                .jsonObject
                .getValue("result")
                .jsonObject
                .getValue("tools")
                .jsonArray
                .map {
                    it.jsonObject
                        .getValue("name")
                        .jsonPrimitive.content
                }
        assertEquals(exposed.map { it.def.name } + listOf("task_run", "task_status", "task_wait", "task_cancel"), names)
    }

    @Test
    fun `instructions`() {
        assertEquals(
            listOf(McpInstructions.INTRO, SystemPrompt.SCREEN_FORMAT),
            McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT),
        )
        assertEquals("mcp-intro", McpInstructions.INTRO.id)
        Golden.assertMatches("mcp/instructions.expected.md", instructions)
    }

    @Test
    fun `tool list, 2026-07-28`() {
        val outcome =
            dispatcher.handle(
                McpPost("2026-07-28", "tools/list", null, McpExchanges.body("tools/list", meta())),
            )
        Golden.assertMatches(
            "mcp/tools-list.2026-07-28.expected.json",
            pretty.encodeToString(JsonElement.serializer(), result(outcome)),
        )
    }

    @Test
    fun `tool list, 2025-11-25 and 2025-06-18`() {
        val lists =
            listOf("2025-11-25", "2025-06-18").map { version ->
                result(dispatcher.handle(McpPost(version, null, null, McpExchanges.body("tools/list", null))))
            }
        assertEquals(lists[0], lists[1])
        Golden.assertMatches(
            "mcp/tools-list.legacy.expected.json",
            pretty.encodeToString(JsonElement.serializer(), lists[0]),
        )
    }

    @Test
    fun `exchanges`() =
        runTest {
            val sample = CallToolResult.of(SAMPLE_RECORD, TaskId("task-1")) { null }!!
            val text = EXCHANGES.joinToString("\n\n") { (title, post) -> render(title, post, sample) }
            Golden.assertMatches("mcp/exchanges.expected.txt", text)
        }

    @Test
    fun `client texts`() {
        val texts = ClientTexts()
        val lines =
            listOf(
                "openedFor(pc-client): ${texts.openedFor("pc-client")}",
                "openedFor(none): ${texts.openedFor(null)}",
                "continued: ${texts.continued}",
                "idleEnd: ${texts.idleEnd}",
                "queueFull: ${texts.queueFull}",
                "paused: ${texts.paused}",
                "notRun: ${texts.notRun}",
                "busy: ${texts.busy}",
                "waiting(USER): ${texts.waiting(WaitReason.USER)}",
                "waiting(HANDOFF): ${texts.waiting(WaitReason.HANDOFF)}",
                "waiting(LOCK): ${texts.waiting(WaitReason.LOCK)}",
            )
        Golden.assertMatches("mcp/client-texts.expected.txt", lines.joinToString("\n"))
    }

    private fun result(outcome: McpOutcome): JsonElement = Json.parseToJsonElement((outcome as McpOutcome.Reply).body)

    /** [post] and the server's answer to it, a call answered with [sample]. */
    private fun render(
        title: String,
        post: McpPost,
        sample: CallToolResult,
    ): String {
        val headers =
            listOfNotNull(
                post.protocolVersion?.let { "MCP-Protocol-Version: $it" },
                post.method?.let { "Mcp-Method: $it" },
                post.name?.let { "Mcp-Name: $it" },
            ).joinToString(" · ").ifEmpty { "(no MCP headers)" }
        val answer =
            when (val outcome = McpExchanges.dispatcher.handle(post)) {
                is McpOutcome.Reply -> {
                    "< ${outcome.status}\n< ${outcome.body}"
                }

                is McpOutcome.Accepted -> {
                    "< 202"
                }

                is McpOutcome.Cancel -> {
                    "< 202, cancel request ${outcome.requestId.toJson()}"
                }

                is McpOutcome.Call -> {
                    "= call ${outcome.tool} ${outcome.arguments} in ${outcome.version.wire}, " +
                        "progress token ${outcome.progressToken?.toJson()}, client ${outcome.client}\n" +
                        "< ${McpExchanges.dispatcher.callResult(outcome, sample)}"
                }
            }
        return "## $title\n> $headers\n> ${post.body}\n$answer"
    }

    private companion object {
        /** What the sample call recorded: a tap, and the diff after it. */
        val SAMPLE_RECORD =
            ToolResultRecorded(
                ToolCallId("mcp-1"),
                "phone_tap",
                ToolResult(
                    ToolStatus.OK,
                    listOf(Part.Text("已点击。"), Part.Text("screen s5 · …")),
                    details =
                        buildJsonObject {
                            put(ToolResult.SCREEN, "s5")
                            putScreenPart(1, ScreenForm.DIFF)
                        },
                ),
            )

        private const val M = "2026-07-28"
        private const val L = "2025-11-25"

        private fun modern(
            method: String,
            params: String = meta(),
            name: String? = null,
        ) = McpPost(M, method, name, McpExchanges.body(method, params))

        private fun legacy(
            method: String,
            params: String? = null,
        ) = McpPost(L, null, null, McpExchanges.body(method, params))

        val EXCHANGES: List<Pair<String, McpPost>> =
            listOf(
                "discover" to modern("server/discover"),
                "tool list" to modern("tools/list"),
                "a call, and the answer to it" to
                    modern(
                        "tools/call",
                        "${meta(
                            extra = ",\"progressToken\":\"pt\"",
                        )},\"name\":\"phone_tap\",\"arguments\":{\"ref\":\"e5\"}",
                        "phone_tap",
                    ),
                "unknown tool" to modern("tools/call", "${meta()},\"name\":\"run_shell\"", "run_shell"),
                "Mcp-Name differs" to modern("tools/call", "${meta()},\"name\":\"phone_tap\"", "phone_observe"),
                "Mcp-Method differs" to McpPost(M, "tools/call", null, McpExchanges.body("tools/list", meta())),
                "_meta version differs from the header" to modern("tools/list", meta("2025-11-25")),
                "no _meta" to McpPost(M, "tools/list", null, McpExchanges.body("tools/list", null)),
                "removed method" to modern("ping"),
                "pagination" to modern("tools/list", "${meta()},\"cursor\":\"c\""),
                "unsupported version" to
                    McpPost("2099-01-01", "tools/list", null, McpExchanges.body("tools/list", meta("2099-01-01"))),
                "no version header" to McpPost(null, "tools/list", null, McpExchanges.body("tools/list", meta())),
                "legacy initialize" to
                    McpPost(
                        null,
                        null,
                        null,
                        McpExchanges.body(
                            "initialize",
                            """"protocolVersion":"2025-06-18",""" +
                                """"capabilities":{},"clientInfo":{"name":"c","version":"1"}""",
                        ),
                    ),
                "legacy ping" to legacy("ping"),
                "legacy tool list" to legacy("tools/list"),
                "legacy call" to legacy("tools/call", "\"name\":\"phone_observe\""),
                "legacy unknown method" to legacy("server/discover"),
                "legacy cancellation" to
                    McpPost(
                        L,
                        null,
                        null,
                        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":3}}""",
                    ),
                "notification" to McpPost(L, null, null, """{"jsonrpc":"2.0","method":"notifications/initialized"}"""),
                "not JSON" to McpPost(M, null, null, "{\"jsonrpc\""),
                "batch" to McpPost(L, null, null, """[{"jsonrpc":"2.0","id":1,"method":"ping"}]"""),
                "null id" to McpPost(L, null, null, """{"jsonrpc":"2.0","id":null,"method":"ping"}"""),
                "repeated key" to
                    McpPost(L, null, null, """{"jsonrpc":"2.0","id":1,"method":"ping","method":"tools/list"}"""),
            )
    }
}
