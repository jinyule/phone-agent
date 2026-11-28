package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long one sign-in HTTP call may take in all: connect, send, wait and read. OkHttp is given
 * whole milliseconds, so [call] must come to 1 ms up to [MAX_AUTH_CALL] in them.
 */
internal class AuthLimits(
    val call: Duration = 30.seconds,
) {
    init {
        require(call.inWholeMilliseconds in 1..MAX_AUTH_CALL.inWholeMilliseconds) {
            "the auth call limit must be 1 ms to $MAX_AUTH_CALL in whole milliseconds"
        }
    }
}

/** The longest [AuthLimits.call]. */
internal val MAX_AUTH_CALL: Duration = 10.minutes

/** What a form POST came to. */
internal sealed interface Posted {
    /** No byte of the request went out: it failed before its headers were written. */
    data object NotSent : Posted

    /** The request may have reached the server, and no complete response came back. */
    data object Unanswered : Posted

    /**
     * A complete response: [status], its `Retry-After` as sent, and [body], or `null` when the body
     * was longer than [MAX_AUTH_BODY].
     */
    class Answered(
        val status: Int,
        val retryAfter: String?,
        val body: ByteArray?,
    ) : Posted
}

/**
 * The HTTP client of sign-in: token, revocation, JWKS and discovery calls. A form POST goes out
 * at most once: connection-failure retries (a 408 among them) and redirects are off, and form
 * bodies are one-shot, which OkHttp never sends twice, also not for the follow-up it makes on a
 * 503 with `Retry-After: 0`. A GET (discovery, JWKS: public reads that change nothing) gets that
 * follow-up, once. No connection is reused, so a stale pooled one cannot fail a request after its
 * bytes went out. Each call is bounded by [AuthLimits.call]. Blocking I/O runs on [io]; cancelling
 * the caller cancels the call.
 */
internal class AuthHttp(
    private val io: CoroutineDispatcher,
    limits: AuthLimits = AuthLimits(),
) {
    private val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .callTimeout(limits.call.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    /**
     * POSTs [form] to [url] once. [Posted.NotSent] only when the request's headers never started
     * to go out; any later failure, a timeout included, is [Posted.Unanswered].
     */
    suspend fun post(
        url: HttpUrl,
        form: List<Pair<String, String>>,
    ): Posted {
        val body = FormBody.Builder().apply { form.forEach { (name, value) -> add(name, value) } }.build()
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", JSON)
                .post(OneShot(body))
                .build()
        val watch = SendWatch()
        val call =
            client
                .newBuilder()
                .eventListener(watch)
                .build()
                .newCall(request)
        val answered = transfer(call) { Posted.Answered(it.code, it.header(RETRY_AFTER), bounded(it)) }
        return answered ?: if (watch.started) Posted.Unanswered else Posted.NotSent
    }

    /** GETs [url]: the body of a 200 no longer than [MAX_AUTH_BODY], else `null`. */
    suspend fun get(url: HttpUrl): ByteArray? {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", JSON)
                .build()
        return transfer(client.newCall(request)) { if (it.code == OK) bounded(it) else null }
    }

    /** Runs [call] and [read]s its response on [io]: `null` when the call failed. */
    private suspend fun <T> transfer(
        call: Call,
        read: (Response) -> T,
    ): T? {
        val result =
            coroutineScope {
                // Cancels the call, which ends a blocking execute or read, when the caller is cancelled.
                val canceller =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            call.cancel()
                        }
                    }
                try {
                    withContext(io) { executed(call, read) }
                } finally {
                    canceller.cancel()
                }
            }
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun <T> executed(
        call: Call,
        read: (Response) -> T,
    ): T? =
        try {
            call.execute().use(read)
        } catch (ignoredFailure: IOException) {
            // Connect, send, timeout or a cut body: the caller tells sent from not sent, and the
            // text may quote the server.
            null
        }
}

/** Notes when a call starts writing its request: from then on it may have reached the server. */
private class SendWatch : EventListener() {
    @Volatile
    var started: Boolean = false
        private set

    override fun requestHeadersStart(call: Call) {
        started = true
    }
}

/** [form] as a body OkHttp never writes twice: no follow-up or retry may resend it. */
private class OneShot(
    private val form: FormBody,
) : RequestBody() {
    override fun contentType(): MediaType? = form.contentType()

    override fun contentLength(): Long = form.contentLength()

    override fun writeTo(sink: BufferedSink) {
        form.writeTo(sink)
    }

    override fun isOneShot(): Boolean = true
}

/** The body of [response], or `null` when it goes past [MAX_AUTH_BODY]. A cut body throws. */
private fun bounded(response: Response): ByteArray? {
    val source = response.body.source()
    return if (source.request(MAX_AUTH_BODY + 1L)) null else source.readByteArray()
}

/** The longest response body sign-in reads: token, error, JWKS and discovery documents. */
internal const val MAX_AUTH_BODY: Int = 64 * 1024

private const val JSON = "application/json"
private const val RETRY_AFTER = "Retry-After"
