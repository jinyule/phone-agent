package dev.phoneagent.core.protocol

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The names a client writes into a request: the specification's spelling, and the ones
 * the server itself reads, so a client built on them is served.
 */
class McpNamesTest {
    @Test
    fun `the names are the specification's`() {
        assertEquals("MCP-Protocol-Version", McpPost.VERSION_HEADER)
        assertEquals("Mcp-Method", McpPost.METHOD_HEADER)
        assertEquals("Mcp-Name", McpPost.NAME_HEADER)
        assertEquals("_meta", McpPost.META)
        assertEquals("io.modelcontextprotocol/protocolVersion", McpPost.META_VERSION)
        assertEquals("io.modelcontextprotocol/clientCapabilities", McpPost.META_CAPABILITIES)
        assertEquals("io.modelcontextprotocol/clientInfo", McpPost.META_CLIENT)
        assertEquals("progressToken", McpPost.PROGRESS_TOKEN)
    }

    @Test
    fun `a call written with the names is served with its client and progress token`() {
        val params =
            buildJsonObject {
                put("name", "phone_observe")
                putJsonObject(McpPost.META) {
                    put(McpPost.META_VERSION, McpExchanges.MODERN)
                    putJsonObject(McpPost.META_CAPABILITIES) {}
                    putJsonObject(McpPost.META_CLIENT) {
                        put("name", "named-client")
                        put("version", "1")
                    }
                    put(McpPost.PROGRESS_TOKEN, "p-1")
                }
            }
        val body =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 4)
                put("method", "tools/call")
                put("params", params)
            }
        val outcome =
            McpExchanges.dispatcher.handle(McpPost(McpExchanges.MODERN, "tools/call", "phone_observe", body.toString()))
        assertTrue(outcome is McpOutcome.Call, "got $outcome")
        val call = outcome as McpOutcome.Call
        assertEquals(Implementation("named-client", "1"), call.client)
        assertEquals(JsonPrimitive("p-1"), call.progressToken?.toJson())
    }
}
