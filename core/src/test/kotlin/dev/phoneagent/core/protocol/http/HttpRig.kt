package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientRig
import dev.phoneagent.core.protocol.Implementation
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.protocol.McpOutcome
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.tool.Tool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import java.net.ServerSocket
import kotlin.time.TimeSource

/**
 * A server's connections over the tasks of [client] (its tools listed), the token [Http.TOKEN],
 * on [config]. Under `runTest` the deadlines run on the test scheduler's time. With [phoneTasks],
 * the task-level tools are listed after the others, and [server] answers them from it.
 */
internal class HttpRig(
    scope: CoroutineScope,
    val client: ClientRig,
    val config: ToolServerConfig = ToolServerConfig(),
    tools: List<Tool> = client.tools,
    val tokens: TokenVerifier = TokenDigest(TokenDigest.digestOf(Http.TOKEN)),
    private val phoneTasks: PhoneTasks? = null,
) {
    val time: TimeSource.WithComparableMarks =
        if (scope is TestScope) scope.testScheduler.timeSource else TimeSource.Monotonic
    val limiter = AuthLimiter(time)
    val dispatcher =
        McpDispatcher(
            tools.map(McpTool::of) + if (phoneTasks == null) emptyList() else TaskTools.listed(client.config),
            "（说明）",
            Implementation("phoneagent", "test"),
        )

    /** Where calls go: the tasks of [client], unless a test puts something else. */
    var submit: suspend (McpOutcome.Call) -> ClientCall = { client.tasks.submit(it) }
    val serving = Serving(config, Gate(config, tokens, limiter), dispatcher, { submit(it) }, client.tasks.texts, time)

    /** A new connection served in [scope], and its job (done once the connection closed). */
    fun connect(scope: CoroutineScope): Pair<FakeConnection, Job> {
        val connection = FakeConnection()
        return connection to scope.launch { McpConnection(connection, serving).serve() }
    }

    /** A server over the same parts, for real sockets, telling [events]. */
    fun server(events: ToolServerEvents = ToolServerEvents()): ToolServer =
        ToolServer(config, tokens, dispatcher, client.tasks, time, events, phoneTasks)

    /**
     * A server over the same parts, built as [server] is, that takes its listening socket from [bind]
     * (called with the configured port) instead of binding that port itself, telling [events].
     */
    fun server(
        bind: (port: Int) -> ServerSocket,
        events: ToolServerEvents = ToolServerEvents(),
    ): ToolServer =
        ToolServer(config, tokens, dispatcher, client.tasks, serverHost(config, time, events, bind), phoneTasks)
}
