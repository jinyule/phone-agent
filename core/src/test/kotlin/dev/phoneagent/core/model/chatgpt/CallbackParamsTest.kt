package dev.phoneagent.core.model.chatgpt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [CallbackParams] parsing, and which callbacks [CallbackExpectation] lets end an attempt. */
class CallbackParamsTest {
    private val issued = ClientId.parse("oaiapp_test-client")!!

    private fun code(query: String) = assertInstanceOf(CallbackParams.Code::class.java, CallbackParams.parse(query))

    @Test
    fun `a code callback, form-decoded`() {
        val params = code("code=ab%2Fc+d&state=s-1&client_id=oaiapp_x&scope=openid+email&iss=x")
        assertEquals("ab/c d", params.code)
        assertEquals("s-1", params.state)
        assertEquals("oaiapp_x", params.clientId)
        assertNull(code("code=c&state=s").clientId)
        assertEquals("é", code("code=%C3%A9&state=s").code, "UTF-8")
        assertEquals("aB", code("code=%61%42&state=s").code, "hex digits in either case")
    }

    @Test
    fun `an error callback`() {
        val params =
            assertInstanceOf(
                CallbackParams.Error::class.java,
                CallbackParams.parse("error=access_denied&state=s&error_description=No"),
            )
        assertEquals("access_denied", params.error)
        assertEquals("s", params.state)
    }

    @Test
    fun `anything ambiguous or malformed is refused`() {
        for (query in listOf(
            "",
            "code=c&state=s&",
            "&code=c&state=s",
            "code=c&&state=s",
            "code=c&state",
            "code=c&state=",
            "code=&state=s",
            "=x&code=c&state=s",
            "code=c&state=s&state=s",
            "code=c&code=c&state=s",
            "code=c&state=s&x=1&x=2",
            "code=c&error=access_denied&state=s",
            "state=s",
            "code=c",
            "error=access_denied",
            "code=c%&state=s",
            "code=c%2&state=s",
            "code=c%zz&state=s",
            "x%zz=1&code=c&state=s",
            "code=c%2g&state=s",
            "code=c%" + Char(0x0660) + Char(0x0661) + "&state=s",
            "code=c%6" + Char(0xFF21) + "&state=s",
            "code=%FF&state=s",
            "code=%C3&state=s",
            "code=a" + Char(0) + "b&state=s",
            "code=a b&state=s",
            "code=é&state=s",
            "code=c&st%61te=s&state=t",
        )) {
            assertNull(CallbackParams.parse(query), query)
        }
    }

    @Test
    fun `the state is compared exactly`() {
        val params = code("code=c&state=abc")
        assertTrue(params.answers("abc"))
        for (other in listOf("abd", "ab", "abcd", "ABC", "")) assertFalse(params.answers(other), other)
    }

    @Test
    fun `toString shows no value`() {
        assertEquals("Code(***)", code("code=secret-code&state=secret-state").toString())
        assertEquals("Error(***)", CallbackParams.parse("error=e&state=secret-state").toString())
        assertEquals("Authorized(***)", CallbackResult.Authorized("secret-code", issued).toString())
        assertEquals("Denied(***)", CallbackResult.Denied("access_denied").toString())
    }

    @Test
    fun `a new registration ends only with the issued client id`() {
        val expected = CallbackExpectation("s", Authorization.NewRegistration)
        val authorized =
            assertInstanceOf(
                CallbackResult.Authorized::class.java,
                expected.check(code("code=c&state=s&client_id=oaiapp_new")),
            )
        assertEquals("c", authorized.code)
        assertEquals("oaiapp_new", authorized.clientId.value)
        assertNull(expected.check(code("code=c&state=s")), "no client id: registration incomplete")
        assertNull(
            expected.check(code("code=c&state=s&client_id=dynamic_agent_client")),
            "the placeholder is not issued",
        )
        assertNull(expected.check(code("code=c&state=s&client_id=a%2Fb")), "not a client id")
        assertNull(expected.check(code("code=c&state=t&client_id=oaiapp_new")), "another state")
    }

    @Test
    fun `a returning sign-in keeps its client id and refuses another`() {
        val expected = CallbackExpectation("s", Authorization.Returning(issued, null, null, consent = false))
        val omitted = assertInstanceOf(CallbackResult.Authorized::class.java, expected.check(code("code=c&state=s")))
        assertEquals(issued, omitted.clientId)
        val same =
            assertInstanceOf(
                CallbackResult.Authorized::class.java,
                expected.check(code("code=c&state=s&client_id=${issued.value}")),
            )
        assertEquals(issued, same.clientId)
        assertNull(expected.check(code("code=c&state=s&client_id=oaiapp_other")))
        assertNull(expected.check(code("code=c&state=t")))
    }

    @Test
    fun `an error with the attempt's state ends it, whatever the client id`() {
        for (authorization in listOf(
            Authorization.NewRegistration,
            Authorization.Returning(issued, null, null, false),
        )) {
            val expected = CallbackExpectation("s", authorization)
            val denied =
                assertInstanceOf(
                    CallbackResult.Denied::class.java,
                    expected.check(CallbackParams.parse("error=access_denied&state=s")!!),
                )
            assertEquals("access_denied", denied.error)
            assertNull(expected.check(CallbackParams.parse("error=access_denied&state=x")!!))
        }
    }
}
