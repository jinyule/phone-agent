@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.Interceptors
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.ReplayChecker
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tools.SystemPrompt
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

/**
 * [ClientTasks] over the real loop, inside a `runTest` scope (virtual time) or any other (real
 * time), launched the way the app is to launch them (design §3.1): the driver as the plan's model,
 * wrapped in a strict [ReplayChecker] (every request must be rebuilt from the log, AGENTS §3.1;
 * without [replay], unwrapped, for a test that counts the log's reads), the MCP instructions as
 * system blocks, [ClientConfig.loopConfig] over [loopBase] (the product's loop), [interceptors]
 * (the defaults). Task n lives in `sessions/pc<n>`, with task id `pc-<n>`. Defaults: every verdict
 * Allow, intents by risk class.
 */
@Suppress("LongParameterList") // Every parameter has a default; tests name the few they change.
internal class ClientRig(
    scope: CoroutineScope,
    val tools: List<Tool> = emptyList(),
    val policy: PolicyEngine = PolicyEngine { _, _, _ -> Verdict.Allow },
    val intents: IntentResolver = IntentResolver { _, risk, seen -> ActionIntent(kindOf(risk), seen?.pkg) },
    val screen: ScreenPort? = null,
    val config: ClientConfig = ClientConfig(),
    val settings: TaskStarted = TaskStarted(SecurityLevel.STANDARD, unattended = false),
    val texts: ClientTexts = ClientTexts(),
    /** When given, the tools of each task, built for the driver's vision (as the app builds the presenter). */
    val toolsFor: ((vision: Boolean) -> List<Tool>)? = null,
    val replay: Boolean = true,
    /** The loop's extensions of every task. */
    val interceptors: Interceptors = Interceptors(),
    /** The product's loop configuration the client's settings go over. */
    val loopBase: LoopConfig = LoopConfig(),
    /** Stands in for each task's model (the driver), inside the replay check. */
    val wrapModel: (ChatModel) -> ChatModel = { it },
    /** What the tasks' session files are read and written through, over [storage]. */
    sessionStorage: (StoragePort) -> StoragePort = { it },
    /** Whether the tasks begin paused ([ClientTasks] `pausedAtStart`). */
    pausedAtStart: Boolean = false,
) {
    val storage = InMemoryStoragePort()
    private val sessions = sessionStorage(storage)
    val launches = mutableListOf<ClientLaunch>()

    /** While set, the phone's task slot is taken: the launcher opens nothing. */
    @Volatile var slotTaken = false

    /** Run as the launcher is asked for each task, before it looks at the slot; it may hold the opening. */
    @Volatile var onLaunch: suspend () -> Unit = {}
    val models = mutableListOf<ChatModel>()
    val uncaught = mutableListOf<Throwable>()

    /** The loops' scope: on the test scheduler under `runTest`, else a child of the given scope. */
    val loopScope: CoroutineScope =
        if (scope is TestScope) {
            CoroutineScope(
                SupervisorJob(scope.backgroundScope.coroutineContext.job) +
                    StandardTestDispatcher(scope.testScheduler) +
                    CoroutineExceptionHandler { _, failure ->
                        uncaught += failure
                        if (failure is AssertionError) scope.launch { throw failure }
                    },
            )
        } else {
            CoroutineScope(
                scope.coroutineContext + SupervisorJob(scope.coroutineContext.job) +
                    CoroutineExceptionHandler { _, failure -> uncaught += failure },
            )
        }

    private val timeSource: TimeSource.WithComparableMarks =
        if (scope is TestScope) scope.testScheduler.timeSource else TimeSource.Monotonic
    private val clock: Clock =
        if (scope is TestScope) Clock { scope.testScheduler.currentTime } else Clock { System.currentTimeMillis() }

    /** The launches given back ([ClientLauncher.withdraw]), in order. */
    val withdrawn = mutableListOf<ClientLaunch>()

    private val launcher =
        object : ClientLauncher {
            override suspend fun launch(model: ChatModel): ClientLaunch? = launched(model)

            override fun withdraw(launch: ClientLaunch) {
                withdrawn += launch
            }
        }

    private suspend fun launched(model: ChatModel): ClientLaunch? {
        onLaunch()
        if (slotTaken) return null
        models += model
        val n = launches.size + 1
        val own = toolsFor?.invoke(model.info.capabilities.vision) ?: tools
        val files = SessionFiles(sessions, StoragePath("sessions/pc$n"))
        val plan =
            RequestPlan(
                if (replay) ReplayChecker(files, strict = true).wrap(wrapModel(model)) else wrapModel(model),
                McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT),
                own.map { it.def },
            )
        val setup =
            AgentSetup(
                taskId = TaskId("pc-$n"),
                files = files,
                plan = plan,
                registry = ToolRegistry(own, ToolGroup.entries),
                policy = policy,
                intents = intents,
                screen = screen,
                clock = clock,
                config = config.loopConfig(loopBase),
                interceptors = interceptors,
                timeSource = timeSource,
            )
        return ClientLaunch(setup, SessionId("s$n"), settings).also { launches += it }
    }

    /** The one audit of [storage], as the storage's owner creates it. */
    val audit = McpAudit(storage, clock)

    val tasks = ClientTasks(launcher, loopScope, audit, config, texts, pausedAtStart)

    /** Task [n]'s files (from 1). */
    fun files(n: Int): SessionFiles = launches[n - 1].setup.files

    /** Task [n]'s log as persisted. */
    suspend fun events(n: Int = 1): List<SessionEvent> = SessionStore.read(files(n)).records.map { it.event }

    /** Task [n]'s `tool/result` of call [id]. */
    suspend fun resultRecord(
        id: String,
        n: Int = 1,
    ): ToolResultRecorded = events(n).filterIsInstance<ToolResultRecorded>().single { it.callId.value == id }

    companion object {
        val CLIENT = Implementation("pc-client", "0.9")

        fun kindOf(risk: RiskClass): IntentKind =
            when (risk) {
                RiskClass.READ -> IntentKind.READ
                RiskClass.WRITE -> IntentKind.INPUT
                RiskClass.OUTWARD -> IntentKind.OUTWARD
                RiskClass.SPEND -> IntentKind.SPEND
                RiskClass.SETUP -> IntentKind.SETTINGS
            }

        /** A modern `tools/call` of [tool] with [arguments] (a reason added) as request [id]. */
        fun call(
            tool: String,
            id: Long = 1,
            arguments: JsonObject = buildJsonObject { put("reason", "看一下") },
            client: Implementation? = CLIENT,
        ): McpOutcome.Call =
            McpOutcome.Call(JsonRpcId.Numeric(id), McpVersion.V2026_07_28, tool, arguments, null, client)
    }
}

/** A launcher for tests where no tool task opens: whatever it is asked, it fails with [why]. */
internal fun launchingNothing(why: String): ClientLauncher =
    object : ClientLauncher {
        override suspend fun launch(model: ChatModel): ClientLaunch = error(why)

        override fun withdraw(launch: ClientLaunch): Unit = error(why)
    }
