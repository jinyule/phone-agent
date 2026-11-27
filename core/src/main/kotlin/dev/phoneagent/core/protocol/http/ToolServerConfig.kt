package dev.phoneagent.core.protocol.http

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Settings of the MCP server (design §5.5, D15, D18). Validated on construction, so a bad value
 * fails where the configuration is loaded. Fixed limits are the constants of the companion.
 *
 * @property port the TCP port on 127.0.0.1, 1024–65535.
 * @property maxBodyBytes the largest request body, 4 KiB – 4 MiB; a larger `Content-Length` is 413.
 * @property maxConnections connections served at once, 1–16; past them, see [maxTurnedAway]. A server
 *   needs at least its tasks' `queueLimit` + 2: a stream for each queued call, one for the running
 *   call, one for a notification ([ToolServer] fails to construct otherwise). The task-level calls'
 *   streams are not in that least number: a `task_wait` holds one while it waits and while its
 *   report is read and sent, its `timeoutMs` bounding only the wait, so a client that keeps such
 *   streams open while its queue is full may be turned away.
 * @property maxTurnedAway connections past [maxConnections] answered 503 at once, 1–16; one more is
 *   closed without an answer. With them the server's threads are bounded: [threads].
 * @property headerDeadlineMs how long a request's head may take from its first byte, 1–60 s: one
 *   deadline for the whole head, not a timeout per read. A new connection gets as long for that
 *   first byte.
 * @property bodyDeadlineMs how long the body may take after the head, 1–60 s.
 * @property keepAliveMs how long a connection waits for the first byte of its next request, 1–300 s.
 * @property streamIntervalMs how often a `tools/call` stream sends a keep-alive or a progress
 *   notification while the call runs, 5–60 s.
 * @property writeDeadlineMs how long one write may stay stuck before the connection is dropped (a
 *   call being streamed then counts as given up), 1–60 s.
 */
public data class ToolServerConfig(
    val port: Int = DEFAULT_PORT,
    val maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
    val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    val maxTurnedAway: Int = DEFAULT_MAX_CONNECTIONS,
    val headerDeadlineMs: Long = DEFAULT_DEADLINE_MS,
    val bodyDeadlineMs: Long = DEFAULT_DEADLINE_MS,
    val keepAliveMs: Long = DEFAULT_KEEP_ALIVE_MS,
    val streamIntervalMs: Long = DEFAULT_STREAM_INTERVAL_MS,
    val writeDeadlineMs: Long = DEFAULT_DEADLINE_MS,
) {
    init {
        require(port in MIN_PORT..MAX_PORT) { "port must be in $MIN_PORT..$MAX_PORT, got $port" }
        require(
            maxBodyBytes in MIN_BODY..MAX_BODY,
        ) { "maxBodyBytes must be in $MIN_BODY..$MAX_BODY, got $maxBodyBytes" }
        require(maxConnections in 1..MAX_CONNECTIONS) {
            "maxConnections must be in 1..$MAX_CONNECTIONS, got $maxConnections"
        }
        require(maxTurnedAway in 1..MAX_CONNECTIONS) {
            "maxTurnedAway must be in 1..$MAX_CONNECTIONS, got $maxTurnedAway"
        }
        requireIn("headerDeadlineMs", headerDeadlineMs, SECOND_MS, MINUTE_MS)
        requireIn("bodyDeadlineMs", bodyDeadlineMs, SECOND_MS, MINUTE_MS)
        requireIn("keepAliveMs", keepAliveMs, SECOND_MS, MAX_KEEP_ALIVE_MS)
        requireIn("streamIntervalMs", streamIntervalMs, MIN_STREAM_INTERVAL_MS, MINUTE_MS)
        requireIn("writeDeadlineMs", writeDeadlineMs, SECOND_MS, MINUTE_MS)
    }

    internal val headerDeadline: Duration get() = headerDeadlineMs.milliseconds
    internal val bodyDeadline: Duration get() = bodyDeadlineMs.milliseconds
    internal val keepAlive: Duration get() = keepAliveMs.milliseconds
    internal val streamInterval: Duration get() = streamIntervalMs.milliseconds
    internal val writeDeadline: Duration get() = writeDeadlineMs.milliseconds

    /**
     * The threads the server's blocking socket calls may take at once: a served connection reads
     * and writes at the same time (a stream watches for its client leaving), a turned-away one
     * writes then reads, and accepting takes one.
     */
    internal val threads: Int get() = 2 * maxConnections + maxTurnedAway + 1

    /** Defaults and the fixed limits. */
    public companion object {
        /**
         * The default port: below every ephemeral range (Linux and Android from 32768, where
         * adbd's wireless debugging port comes from; macOS and Windows from 49152, where
         * `adb forward` binds on the computer) and below the app's fallback scan for that port
         * (from 30000), in a block IANA has left unassigned.
         */
        public const val DEFAULT_PORT: Int = 29470

        /** 256 KiB. */
        public const val DEFAULT_MAX_BODY_BYTES: Int = 256 * KIB

        /** Six connections: the default queue (`ClientConfig.DEFAULT_QUEUE_LIMIT`, 4) plus 2. */
        public const val DEFAULT_MAX_CONNECTIONS: Int = 6

        /** The longest request line and headers together, the final empty line included; more is 431. */
        public const val MAX_HEAD_BYTES: Int = 16 * KIB

        /** The most header lines a request may have; more is 431. */
        public const val MAX_HEADERS: Int = 64

        /**
         * Failed authentications within [AUTH_WINDOW_MS] after which every request is refused (429)
         * for [AUTH_BLOCK_MS], the right token included.
         */
        public const val AUTH_FAILURES: Int = 10

        /** The window failed authentications are counted in. */
        public const val AUTH_WINDOW_MS: Long = 60_000

        /** How long every request is refused once there were too many failures. */
        public const val AUTH_BLOCK_MS: Long = 60_000
    }
}

private fun requireIn(
    name: String,
    value: Long,
    min: Long,
    max: Long,
) {
    require(value in min..max) { "$name must be in $min..$max, got $value" }
}

private const val KIB = 1024
private const val MIN_PORT = 1024
private const val MAX_PORT = 65_535
private const val MIN_BODY = 4 * KIB
private const val MAX_BODY = 4 * KIB * KIB
private const val MAX_CONNECTIONS = 16
private const val SECOND_MS = 1_000L
private const val MINUTE_MS = 60_000L
private const val MAX_KEEP_ALIVE_MS = 300_000L
private const val MIN_STREAM_INTERVAL_MS = 5_000L
private const val DEFAULT_DEADLINE_MS = 10_000L
private const val DEFAULT_KEEP_ALIVE_MS = 30_000L
private const val DEFAULT_STREAM_INTERVAL_MS = 15_000L
