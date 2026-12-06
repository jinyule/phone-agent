package dev.phoneagent.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SentAddressTest {
    @Test
    fun `an address is sent in OkHttp's form, its path also decoded`() {
        val sent =
            listOf(
                "https://[2001:0db8:0:0:0:0:0:aabb]/v1",
                "http://127.0.0.1:08080/v1",
                "https://EXAMPLE.COM:443/v1/a/x/../b/./c",
                "https://sample.invalid/v1/x/%2e%2e/%70a%2Dtest",
                " https://sample.invalid ",
            ).map(::sentAddress)
        assertEquals(
            listOf(
                listOf("https://[2001:db8::aabb]/v1/", "/v1/"),
                listOf("http://127.0.0.1:8080/v1/", "/v1/"),
                listOf("https://example.com/v1/a/b/c/", "/v1/a/b/c/"),
                listOf("https://sample.invalid/v1/%70a%2Dtest/", "/v1/pa-test/"),
                listOf("https://sample.invalid/", "/"),
            ),
            sent,
        )
    }

    @Test
    fun `an address OkHttp refuses has no sent form`() {
        assertEquals(listOf(emptyList<String>(), emptyList()), listOf("not a url", "ftp://host").map(::sentAddress))
    }
}
