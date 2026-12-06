package dev.phoneagent.app.model.setup

/**
 * Addresses that OkHttp sends in another form than they are written, each with a synthetic key
 * that is part of the sent form only: the address check has to find the key in either.
 *
 * @property baseUrl the address as written.
 * @property key a key that is part of the address as sent.
 */
internal data class SentAddressShape(
    val baseUrl: String,
    val key: String,
)

/** The shapes by name: an IPv6 address written in full, a port with leading zeros, dot segments, a host in capitals. */
internal val SENT_ADDRESS_SHAPES: Map<String, SentAddressShape> =
    mapOf(
        "IPv6 in full" to SentAddressShape("https://[2001:0db8:0:0:0:0:0:aabb]/v1", "2001:db8::aabb"),
        "loopback IPv6 in full" to SentAddressShape("http://[0:0:0:0:0:0:0:1]:8080/v1", "[::1]:8080"),
        "port with a leading zero" to SentAddressShape("https://sample.invalid:043127/v1", "sample.invalid:43127"),
        "local port with a leading zero" to SentAddressShape("http://127.0.0.1:08080/v1", "127.0.0.1:8080"),
        "a dot-dot segment" to SentAddressShape("https://sample.invalid/v1/pa/x/../test-not-real", "pa/test-not-real"),
        "a dot segment" to SentAddressShape("https://sample.invalid/v1/pa/./test-not-real", "pa/test-not-real"),
        "an escaped dot-dot segment" to
            SentAddressShape("https://sample.invalid/v1/pa/x/%2e%2e/test-not-real", "pa/test-not-real"),
        "a host in capitals with its port" to SentAddressShape("https://EXAMPLE.COM:8443/v1", "example.com:8443"),
        "a host in capitals with its path" to SentAddressShape("https://EXAMPLE.COM/v1", "example.com/v1"),
    )
