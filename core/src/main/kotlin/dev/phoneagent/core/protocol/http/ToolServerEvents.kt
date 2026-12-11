package dev.phoneagent.core.protocol.http

/**
 * What a [ToolServer] tells its owner about the connections it does not serve, for the counts the
 * owner shows. Each is called on the accepting coroutine, before the connection is answered or
 * closed, so a client that saw the outcome finds it counted; it must return at once and not throw.
 *
 * @property acceptFailed an accept failed while the socket stayed open and is waited out; told the
 *   exception's class name, never its message.
 * @property turnedAway a connection past [ToolServerConfig.maxConnections] is answered 503.
 * @property dropped a connection past [ToolServerConfig.maxTurnedAway] more is closed unanswered.
 */
public class ToolServerEvents(
    public val acceptFailed: (exceptionClass: String) -> Unit = {},
    public val turnedAway: () -> Unit = {},
    public val dropped: () -> Unit = {},
)
