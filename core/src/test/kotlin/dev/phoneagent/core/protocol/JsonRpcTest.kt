package dev.phoneagent.core.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class JsonRpcTest {
    @Test
    fun `a request with an integer id`() {
        val parsed = JsonRpc.parse("""{"jsonrpc":"2.0","id":7,"method":"tools/list","params":{"a":1}}""")
        assertEquals(
            JsonRpcParse.Valid(
                JsonRpcMessage.Request(JsonRpcId.Numeric(7), "tools/list", buildJsonObject { put("a", 1) }),
            ),
            parsed,
        )
    }

    @Test
    fun `a request with a string id and no params`() {
        val parsed = JsonRpc.parse("""{"jsonrpc":"2.0","id":"r-1","method":"ping"}""")
        assertEquals(JsonRpcParse.Valid(JsonRpcMessage.Request(JsonRpcId.Text("r-1"), "ping", null)), parsed)
    }

    @Test
    fun `integer ids cover the range of a Long and no more`() {
        assertEquals(JsonRpcId.Numeric(Long.MAX_VALUE), idOf("${Long.MAX_VALUE}"))
        assertEquals(JsonRpcId.Numeric(Long.MIN_VALUE), idOf("${Long.MIN_VALUE}"))
        assertEquals(JsonRpcId.Numeric(-3), idOf("-3"))
        assertInvalid(null, "id must be", """{"jsonrpc":"2.0","id":9223372036854775808,"method":"ping"}""")
    }

    @Test
    fun `ids that are not a string or an integer make the request invalid without an id`() {
        for (id in listOf("null", "true", "1.5", "1.0", "1e3", "[1]", "{}")) {
            assertInvalid(null, "id must be", """{"jsonrpc":"2.0","id":$id,"method":"ping"}""")
        }
    }

    @Test
    fun `a string id may have 128 characters, not 129`() {
        val longest = "x".repeat(JsonRpcId.MAX_LENGTH)
        assertEquals(JsonRpcId.Text(longest), idOf("\"$longest\""))
        assertInvalid(null, "id must be", """{"jsonrpc":"2.0","id":"${longest}x","method":"ping"}""")
        assertThrows<IllegalArgumentException> { JsonRpcId.Text(longest + "x") }
    }

    @Test
    fun `a notification has no id`() {
        val parsed = JsonRpc.parse("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(JsonRpcParse.Valid(JsonRpcMessage.Notification("notifications/initialized", null)), parsed)
        val withParams = JsonRpc.parse("""{"jsonrpc":"2.0","method":"n","params":{}}""")
        assertEquals(JsonRpcParse.Valid(JsonRpcMessage.Notification("n", JsonObject(emptyMap()))), withParams)
    }

    @Test
    fun `text that is not strict JSON is a parse error without an id`() {
        for (body in listOf(
            "",
            "{",
            "{\"jsonrpc\":\"2.0\",}",
            "{jsonrpc:\"2.0\"}",
            "{} {}",
            "// x\n{}",
            ":",
            "[1:2]",
        )) {
            val parsed = JsonRpc.parse(body) as JsonRpcParse.Invalid
            assertEquals(null, parsed.id, body)
            assertEquals(JsonRpcError(JsonRpcError.PARSE_ERROR, "Parse error"), parsed.error, body)
        }
    }

    @Test
    fun `batches and other non-objects are invalid`() {
        assertInvalid(null, "not a batch", """[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")
        assertInvalid(null, "not a batch", "\"ping\"")
        assertInvalid(null, "not a batch", "1")
    }

    @Test
    fun `jsonrpc must be the string 2_0`() {
        assertInvalid(JsonRpcId.Numeric(1), "jsonrpc must be", """{"id":1,"method":"ping"}""")
        assertInvalid(JsonRpcId.Numeric(1), "jsonrpc must be", """{"jsonrpc":2.0,"id":1,"method":"ping"}""")
        assertInvalid(JsonRpcId.Numeric(1), "jsonrpc must be", """{"jsonrpc":"1.0","id":1,"method":"ping"}""")
    }

    @Test
    fun `responses from the client are not accepted`() {
        assertInvalid(JsonRpcId.Numeric(1), "responses are not accepted", """{"jsonrpc":"2.0","id":1,"result":{}}""")
        assertInvalid(
            JsonRpcId.Numeric(1),
            "responses are not accepted",
            """{"jsonrpc":"2.0","id":1,"error":{"code":1,"message":"m"}}""",
        )
    }

    @Test
    fun `method must be a string`() {
        assertInvalid(JsonRpcId.Numeric(1), "method must be a string", """{"jsonrpc":"2.0","id":1}""")
        assertInvalid(JsonRpcId.Numeric(1), "method must be a string", """{"jsonrpc":"2.0","id":1,"method":5}""")
        assertInvalid(null, "method must be a string", """{"jsonrpc":"2.0","method":null}""")
    }

    @Test
    fun `params must be an object`() {
        assertInvalid(
            JsonRpcId.Numeric(1),
            "params must be an object",
            """{"jsonrpc":"2.0","id":1,"method":"m","params":[1]}""",
        )
        assertInvalid(null, "params must be an object", """{"jsonrpc":"2.0","method":"m","params":null}""")
    }

    @Test
    fun `nesting deeper than the limit is rejected before parsing`() {
        // The message and its params are two levels; with these, 64.
        val deepest = "[".repeat(JsonRpc.MAX_DEPTH - 2) + "]".repeat(JsonRpc.MAX_DEPTH - 2)
        val ok = """{"jsonrpc":"2.0","id":1,"method":"m","params":{"a":$deepest}}"""
        assertEquals(JsonRpcParse.Valid::class, JsonRpc.parse(ok)::class)
        val tooDeep = """{"jsonrpc":"2.0","id":1,"method":"m","params":{"a":[$deepest]}}"""
        assertInvalid(null, "nesting deeper than 64", tooDeep)
        // Far deeper than the parser's stack would take.
        assertInvalid(null, "nesting deeper than 64", "[".repeat(1_000_000))
    }

    @Test
    fun `an object that repeats a key is rejected`() {
        assertInvalid(null, "repeats a key", """{"jsonrpc":"2.0","id":1,"id":2,"method":"m"}""")
        assertInvalid(
            null,
            "repeats a key",
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"a","name":"b"}}""",
        )
    }

    @Test
    fun `members the server does not know are ignored`() {
        val parsed = JsonRpc.parse("""{"jsonrpc":"2.0","id":1,"method":"m","extra":{"x":[1]}}""")
        assertEquals(JsonRpcParse.Valid(JsonRpcMessage.Request(JsonRpcId.Numeric(1), "m", null)), parsed)
    }

    @Test
    fun `answers are written with the id as it came`() {
        assertEquals(
            """{"jsonrpc":"2.0","id":7,"result":{}}""",
            JsonRpc.result(JsonRpcId.Numeric(7), JsonObject(emptyMap())),
        )
        assertEquals(
            """{"jsonrpc":"2.0","id":"a\"b","error":{"code":-32601,"message":"Method not found"}}""",
            JsonRpc.error(JsonRpcId.Text("a\"b"), JsonRpcError(JsonRpcError.METHOD_NOT_FOUND, "Method not found")),
        )
        assertEquals(
            """{"jsonrpc":"2.0","error":{"code":-32700,"message":"Parse error","data":{"k":1}}}""",
            JsonRpc.error(null, JsonRpcError(JsonRpcError.PARSE_ERROR, "Parse error", buildJsonObject { put("k", 1) })),
        )
        assertEquals(
            """{"jsonrpc":"2.0","method":"notifications/progress","params":{"progress":1}}""",
            JsonRpc.notification("notifications/progress", buildJsonObject { put("progress", 1) }),
        )
        assertEquals(JsonPrimitive(7L), JsonRpcId.Numeric(7).toJson())
    }

    private fun idOf(literal: String): JsonRpcId? {
        val parsed = JsonRpc.parse("""{"jsonrpc":"2.0","id":$literal,"method":"m"}""")
        return ((parsed as JsonRpcParse.Valid).message as JsonRpcMessage.Request).id
    }

    private fun assertInvalid(
        id: JsonRpcId?,
        reason: String,
        body: String,
    ) {
        val parsed = JsonRpc.parse(body)
        val invalid = parsed as? JsonRpcParse.Invalid ?: error("expected invalid, got $parsed for $body")
        assertEquals(id, invalid.id, body)
        assertEquals(JsonRpcError.INVALID_REQUEST, invalid.error.code, body)
        assertTrue(invalid.error.message.startsWith("Invalid request: "), invalid.error.message)
        assertTrue(reason in invalid.error.message, "${invalid.error.message} lacks '$reason'")
    }
}
