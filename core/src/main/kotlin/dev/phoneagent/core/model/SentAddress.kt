package dev.phoneagent.core.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * [baseUrl] in the forms the adapters send it, which can differ from the text as written: the URL
 * OkHttp builds for `{baseUrl}/…`, up to the endpoint (scheme and host in lower case, an IPv6
 * address compressed, the port without leading zeros and left out when it is the scheme's, `.` and
 * `..` segments resolved, escaped as OkHttp escapes), and its path with escapes decoded (what the
 * server reads). Empty when OkHttp refuses [baseUrl], which a [ProviderProfile] refuses too.
 */
public fun sentAddress(baseUrl: String): List<String> {
    val url = "${baseUrl.trim()}/".toHttpUrlOrNull() ?: return emptyList()
    return listOf(url.toString(), url.pathSegments.joinToString("/", prefix = "/"))
}
