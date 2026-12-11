package dev.phoneagent.core.model

import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ErrorDiagnosticTest {
    @Test
    fun `a diagnostic holds an HTTP status or none, and identifiers`() {
        for (status in listOf(null, 100, 401, 599)) ErrorDiagnostic(status, BodyShape.OTHER)
        ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, "c".repeat(128), "req-1.a:b_C")
        for (status in listOf(0, 99, 600)) {
            assertThrows<IllegalArgumentException>("$status") { ErrorDiagnostic(status, BodyShape.OTHER) }
        }
    }

    @Test
    fun `a value that is not an identifier is refused without being echoed`() {
        val refused = listOf("", "has space", "c".repeat(129), "plan/token", "t" + Char(0xE9))
        for (value in refused) {
            val code = assertThrows<IllegalArgumentException> { ErrorDiagnostic(401, BodyShape.OTHER, code = value) }
            val id = assertThrows<IllegalArgumentException> { ErrorDiagnostic(401, BodyShape.OTHER, requestId = value) }
            for (error in listOf(code, id)) {
                assertFalse(value.isNotEmpty() && value in error.message.orEmpty(), "echoed ${value.length} chars")
            }
        }
    }

    @Test
    fun `a diagnostic is written and read back as it is`() {
        val diagnostic = ErrorDiagnostic(403, BodyShape.DETAIL, "usage_not_included", "req_1")
        val json = Json.encodeToString(ErrorDiagnostic.serializer(), diagnostic)
        assertEquals("""{"status":403,"body":"DETAIL","code":"usage_not_included","requestId":"req_1"}""", json)
        assertEquals(diagnostic, Json.decodeFromString(ErrorDiagnostic.serializer(), json))
        assertThrows<IllegalArgumentException> {
            Json.decodeFromString(ErrorDiagnostic.serializer(), """{"status":403,"body":"DETAIL","code":"no way"}""")
        }
    }

    @Test
    fun `an error carries no diagnostic until its adapter sets one`() {
        val error = ModelError.Auth("refused")
        assertEquals(null, error.diagnostic)
        error.diagnostic = ErrorDiagnostic(401, BodyShape.EMPTY)
        assertEquals(ErrorDiagnostic(401, BodyShape.EMPTY), error.diagnostic)
    }
}
