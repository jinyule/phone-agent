package dev.phoneagent.eval.mcp

import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.Implementation
import dev.phoneagent.core.protocol.McpAudit
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.protocol.http.TokenDigest
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.protocol.http.ToolServerConfig
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tools.SystemPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * The phone in a JVM: core's real [ToolServer] on a free loopback port, its computer tasks
 * assembled the way the product assembles its agent (the policy and the phase-1 tools the computer
 * is given), driving [screen], in real time. Task n lives in `sessions/pc<n>` of the storage, as
 * task `pc-<n>`; [unattended] is its attendance. It tells a computer [instructions]; [ports] give its
 * display, token and storage. With [phoneTasks] it also serves the task-level tools over them, listed
 * last. Close it after each test.
 */
@Suppress("InjectDispatcher") // Real sockets: the server, the loop and the client need real threads.
internal class JvmPhone(
    val screen: ScriptedScreen = ScriptedScreen(CHAT),
    unattended: Boolean = false,
    config: ClientConfig = ClientConfig(vision = false),
    instructions: String = INSTRUCTIONS,
    phoneTasks: PhoneTasks? = null,
    ports: JvmPorts = JvmPorts(screen, TOKEN),
) : AutoCloseable {
    private val storage = ports.storage
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val parts = assemble(FakeChatModel(info = NO_VISION), PRODUCT)

    /** The tools the computer is given, as the phone builds them. */
    val tools: List<Tool> = parts.registry.tools.filter { it.group == ToolGroup.PHONE || it.def.name == "hand_to_user" }

    /** Every task launched, in order. */
    val launches = mutableListOf<ClientLaunch>()

    private val launcher =
        object : ClientLauncher {
            override suspend fun launch(model: ChatModel): ClientLaunch {
                val n = launches.size + 1
                val setup =
                    AgentSetup(
                        taskId = TaskId("pc-$n"),
                        files = SessionFiles(storage, StoragePath("sessions/pc$n")),
                        plan =
                            RequestPlan(
                                model,
                                McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT),
                                tools.map { it.def },
                            ),
                        registry = ToolRegistry(tools, ToolGroup.entries),
                        policy = parts.policy,
                        intents = parts.intents,
                        screen = ports.display,
                        clock = Clock { System.currentTimeMillis() },
                        config = config.loopConfig(),
                        rules = parts.policyRules,
                    )
                return ClientLaunch(
                    setup,
                    SessionId("s$n"),
                    TaskStarted(SecurityLevel.STANDARD, unattended),
                ).also { launches += it }
            }

            // The JVM phone has no task slot of its own to give back.
            override fun withdraw(launch: ClientLaunch) = Unit
        }

    /** The computer tasks. */
    val tasks = ClientTasks(launcher, scope, McpAudit(storage, Clock { System.currentTimeMillis() }), config)

    private val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
    private val server =
        ToolServer(
            ToolServerConfig(port = port),
            TokenDigest(TokenDigest.digestOf(ports.token.reveal())),
            McpDispatcher(listed(phoneTasks, config), instructions, Implementation("phoneagent", "test")),
            tasks,
            phoneTasks = phoneTasks,
        )

    /** What `tools/list` lists: the computer's tools, then the task-level tools when [phoneTasks] is given. */
    private fun listed(
        phoneTasks: PhoneTasks?,
        config: ClientConfig,
    ): List<McpTool> = tools.map(McpTool::of) + if (phoneTasks == null) emptyList() else TaskTools.listed(config)

    init {
        server.start(scope)
    }

    /** Where the server listens. */
    val endpoint: HttpUrl = "http://127.0.0.1:$port/mcp".toHttpUrl()

    /** A client of this phone with [token], over [http]. */
    fun client(
        token: Secret = TOKEN,
        http: OkHttpClient = HTTP,
    ): McpClient = McpClient(endpoint, token, http, Dispatchers.IO)

    /** Task [n]'s log as persisted (from 1). */
    fun events(n: Int = 1): List<SessionEvent> =
        runBlocking { SessionStore.read(launches[n - 1].setup.files).records.map { it.event } }

    override fun close() {
        server.close()
        runBlocking { tasks.close() }
        scope.cancel()
    }

    companion object {
        /** A well-formed token of low entropy (no secret scanner takes it for one). */
        val TOKEN = Secret("testtoken" + "A".repeat(TokenDigest.TOKEN_LENGTH - "testtoken".length))

        /** What the server tells a model. */
        const val INSTRUCTIONS = "（说明）"

        val PRODUCT = ProductConfig(setOf("dev.phoneagent"), setOf("PhoneAgent"))

        val NO_VISION =
            FakeChatModel.INFO.copy(
                capabilities = ModelCapabilities(tools = true, vision = false, contextTokens = 200_000),
            )

        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** Clients wait at most this long for a byte: a stream that stalls fails the test. */
        val HTTP: OkHttpClient =
            OkHttpClient
                .Builder()
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()

        private fun element(
            ref: String,
            role: ElementRole,
            name: String?,
            bounds: Bounds,
            states: Set<ElementState> = setOf(ElementState.CLICKABLE),
        ) = UiElement(ref = ElementRef(ref), role = role, name = name, bounds = bounds, states = states, window = 1)

        /** A chat page: back (e1), a message (e2), the input (e9) and the send button (e10). */
        val CHAT: ScreenSnapshot =
            ScriptedScreen
                .snapshotOf(
                    "s12",
                    pkg = "com.example.chat",
                    elements =
                        listOf(
                            element("e1", ElementRole.BUTTON, "返回", Bounds(0, 30, 80, 90)),
                            element("e2", ElementRole.TEXT, "张三：明天几点到？", Bounds(40, 200, 700, 260), emptySet()),
                            element(
                                "e9",
                                ElementRole.INPUT,
                                null,
                                Bounds(100, 930, 860, 980),
                                setOf(ElementState.EDITABLE),
                            ),
                            element("e10", ElementRole.BUTTON, "发送", Bounds(880, 930, 980, 980)),
                        ),
                ).copy(id = SnapshotId("s12"), quality = TreeQuality.GOOD)
    }
}

/**
 * What a [JvmPhone]'s tasks read and act on ([display]), the [token] it takes, and where its logs and
 * audit go ([storage]).
 */
internal class JvmPorts(
    val display: ScreenPort,
    val token: Secret,
    val storage: StoragePort = InMemoryStoragePort(),
)
