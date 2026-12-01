package dev.phoneagent.core.protocol

import dev.phoneagent.core.protocol.McpExchanges.MODERN
import dev.phoneagent.core.protocol.McpExchanges.dispatcher
import dev.phoneagent.core.protocol.McpExchanges.json
import dev.phoneagent.core.protocol.McpExchanges.replied
import dev.phoneagent.core.testing.FakeTool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** What every revision shares: framing errors, notifications, construction. */
class McpDispatcherTest {
    @Test
    fun `a body that is not one message is 400 with the reason, and the id when it was read`() {
        assertEquals(
            json("""{"jsonrpc":"2.0","error":{"code":-32700,"message":"Parse error"}}"""),
            replied(400, post(MODERN, "{")),
        )
        assertEquals(
            json("""{"code":-32600,"message":"Invalid request: params must be an object"}"""),
            replied(400, post(MODERN, """{"jsonrpc":"2.0","id":5,"method":"tools/list","params":[]}"""))["error"],
        )
        assertEquals(
            json("5"),
            replied(400, post(MODERN, """{"jsonrpc":"2.0","id":5,"method":"tools/list","params":[]}"""))["id"],
        )
        val batch = replied(400, post("2025-11-25", """[{"jsonrpc":"2.0","id":1,"method":"ping"}]"""))
        assertEquals(listOf("jsonrpc", "error"), batch.keys.toList())
        assertEquals(
            json("""{"code":-32600,"message":"Invalid request: the body must be one JSON object, not a batch"}"""),
            batch["error"],
        )
    }

    @Test
    fun `notifications are taken without an answer`() {
        val bodies =
            listOf(
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","method":"notifications/roots/list_changed","params":{}}""",
                """{"jsonrpc":"2.0","method":"notifications/progress","params":{"requestId":1}}""",
            )
        for (header in listOf(null, MODERN, "2025-11-25", "2025-06-18")) {
            for (body in bodies) assertEquals(McpOutcome.Accepted, post(header, body), "$header $body")
        }
    }

    @Test
    fun `a notification whose version header is not served is 400 UnsupportedProtocolVersion without an id`() {
        val bodies =
            listOf(
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                cancelled("4"),
            )
        for (header in listOf("1999-01-01", "2099-01-01", "2025-03-26", "")) {
            for (body in bodies) {
                val expected =
                    json(
                        """
                        {"jsonrpc":"2.0","error":{"code":-32022,"message":"Unsupported protocol version",
                         "data":{"supported":["2026-07-28","2025-11-25","2025-06-18"],"requested":"$header"}}}
                        """.trimIndent(),
                    )
                assertEquals(expected, replied(400, post(header, body)), "$header $body")
            }
        }
    }

    @Test
    fun `a legacy cancellation names the request to cancel`() {
        for (version in listOf("2025-11-25", "2025-06-18")) {
            assertEquals(McpOutcome.Cancel(JsonRpcId.Numeric(4)), post(version, cancelled("4")), version)
            assertEquals(McpOutcome.Cancel(JsonRpcId.Text("r")), post(version, cancelled("\"r\"")), version)
        }
    }

    @Test
    fun `a cancellation outside a legacy exchange, or without a request id, cancels nothing`() {
        for (header in listOf(null, MODERN)) {
            assertEquals(McpOutcome.Accepted, post(header, cancelled("4")), "$header")
        }
        assertEquals(McpOutcome.Accepted, post("2025-11-25", cancelled("true")))
        assertEquals(
            McpOutcome.Accepted,
            post("2025-11-25", """{"jsonrpc":"2.0","method":"notifications/cancelled"}"""),
        )
        assertEquals(
            McpOutcome.Accepted,
            post("2025-11-25", """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"reason":"x"}}"""),
        )
    }

    @Test
    fun `tool names must be unique`() {
        val tool = McpTool.of(FakeTool("phone_tap"))
        assertThrows<IllegalArgumentException> { McpDispatcher(listOf(tool, tool), "", McpExchanges.SERVER) }
    }

    private fun cancelled(requestId: String): String =
        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$requestId,"reason":"user"}}"""

    private fun post(
        version: String?,
        body: String,
    ): McpOutcome = dispatcher.handle(McpPost(version, null, null, body))
}
