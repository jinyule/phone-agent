package dev.phoneagent.eval.task

import java.net.URI
import java.net.URISyntaxException

/**
 * Whether [url] is a page of the fake server as the phone reaches it: `http://127.0.0.1:<port>` and
 * a path of lower-case segments, nothing else (no user info, query or fragment).
 */
internal fun isLocalPage(url: String): Boolean = localPagePort(url) != null

/**
 * The port of [url] when it is a page of the fake server ([isLocalPage]), or `null`. The URL is
 * parsed as a URI and must equal the form it is rebuilt to, so no regex runs over the whole value
 * and nothing the URI parser reads differently from a browser (user info, a padded port, another
 * host) passes.
 */
internal fun localPagePort(url: String): Int? {
    val uri = url.takeIf { it.length <= MAX_URL_LENGTH }?.let(::uriOf) ?: return null
    val path = uri.rawPath.orEmpty()
    val segments = path.removePrefix("/").split('/')
    val pathIsPages = path.isEmpty() || (path.startsWith("/") && segments.all(PAGE_SEGMENT::matches))
    val page = pathIsPages && uri.port in PORTS && url == "http://$LOOPBACK:${uri.port}$path"
    return uri.port.takeIf { page }
}

private fun uriOf(url: String): URI? =
    try {
        URI(url)
    } catch (ignoredNotAUri: URISyntaxException) {
        // Not even a URI, so not a page of the fake server.
        null
    }

/** The address the phone reaches the fake server at, through `adb reverse`. */
internal const val LOOPBACK: String = "127.0.0.1"
private const val MAX_URL_LENGTH = 2048
private val PORTS = 1..65_535

/**
 * The longest path, `/` included, of a page [localPagePort] takes on every port: [MAX_URL_LENGTH] less
 * `http://127.0.0.1:65535`. [PromptLinks] fails a longer one when the task loads.
 */
internal val MAX_PAGE_PATH: Int = MAX_URL_LENGTH - "http://$LOOPBACK:${PORTS.last}".length
private val PAGE_SEGMENT = Regex("[a-z0-9-]*")
