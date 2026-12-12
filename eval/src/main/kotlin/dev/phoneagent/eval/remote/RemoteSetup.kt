package dev.phoneagent.eval.remote

import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.Chain
import dev.phoneagent.core.agent.Interceptor
import dev.phoneagent.core.agent.ReasoningDropRecovery
import dev.phoneagent.core.agent.Recovery
import dev.phoneagent.core.agent.RequestFailure
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.assembly.ProductAssembly
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tools.SystemPrompt
import dev.phoneagent.eval.mcp.Discovery
import dev.phoneagent.eval.mcp.McpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The phone and this checkout are not one build: their tool lists or instructions differ. */
internal class BuildMismatchException(
    message: String,
) : RuntimeException(message)

/**
 * The tools the phone gives a computer, as [built] holds them: the PHONE group and
 * `hand_to_user`, in order.
 */
internal fun phoneTools(built: List<Tool>): List<Tool> =
    built.filter {
        it.group == ToolGroup.PHONE ||
            it.def.name == HAND_TO_USER
    }

/** What a computer's model is told about the phone tools: the instructions this checkout builds. */
internal val INSTRUCTIONS = McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT)

/**
 * Checks that the phone and this checkout are one build: [discovery]'s instructions are this
 * checkout's text of [INSTRUCTIONS]; [tools] other than the task-level ones hold [phoneTools] of
 * [built], in order; and [tools] hold each task-level tool the harness calls ([TaskTools.names]),
 * once, as [TaskTools.listed] makes it with the phone's own longest wait (the bound of its
 * `task_wait`, a setting of the phone). Each tool is compared byte for byte as `McpTool` writes it.
 * Throws [BuildMismatchException] naming the first tool that differs, never its text.
 */
internal fun checkSameBuild(
    built: List<Tool>,
    discovery: Discovery,
    tools: List<JsonObject>,
) {
    val (tasks, listed) = tools.partition { nameOf(it) in TaskTools.names }
    val ours = phoneTools(built).map { McpTool.of(it).toJson() }
    val first = ours.zip(listed).indexOfFirst { (mine, theirs) -> mine.toString() != theirs.toString() }
    val mismatch =
        when {
            discovery.instructions != McpInstructions.text(INSTRUCTIONS) -> {
                "the phone's instructions are not this checkout's"
            }

            first >= 0 -> {
                "the phone's tool ${ours[first]["name"]} is not this checkout's"
            }

            ours.size != listed.size -> {
                "the phone lists ${listed.size} tools, this checkout ${ours.size}"
            }

            else -> {
                taskToolsMismatch(tasks)
            }
        }
    if (mismatch != null) throw BuildMismatchException(mismatch)
}

/**
 * Why [listed], the task-level tools the phone lists, are not this checkout's: one missing or listed
 * twice, or one that differs from what [TaskTools.listed] makes with the longest wait the phone's
 * `task_wait` gives; `null` when they are.
 */
private fun taskToolsMismatch(listed: List<JsonObject>): String? {
    val config = listed.firstOrNull { nameOf(it) == TaskTools.WAIT }?.let(::waitConfig)
    val ours = TaskTools.listed(config ?: ClientConfig())
    val names = listed.map { "${nameOf(it)}" }.sorted()
    val oursNames = ours.map { it.def.name }
    return when {
        names != oursNames.sorted() -> {
            "the phone lists $names of the task-level tools, ${listed.size} in all; this checkout $oursNames"
        }

        config == null -> {
            "the phone's tool ${TaskTools.WAIT} is not this checkout's"
        }

        else -> {
            ours
                .firstOrNull { tool -> listed.none { it.toString() == tool.toJson().toString() } }
                ?.let { "the phone's tool ${it.def.name} is not this checkout's" }
        }
    }
}

/**
 * The phone's settings as far as its `task_wait` [tool] shows them: the longest wait, its
 * `timeoutMs` maximum; `null` when it gives none a phone could be set to.
 */
private fun waitConfig(tool: JsonObject): ClientConfig? {
    val maximum =
        (tool["inputSchema"] as? JsonObject)
            ?.let { it["properties"] as? JsonObject }
            ?.let { it["timeoutMs"] as? JsonObject }
            ?.let { it["maximum"] as? JsonPrimitive }
    val bound = if (maximum == null || maximum.isString) null else maximum.content.toLongOrNull()
    return try {
        bound?.let { ClientConfig(maxWaitMs = it) }
    } catch (ignoredOutOfRange: IllegalArgumentException) {
        // No phone can be set to it, so no phone of this build lists it.
        null
    }
}

/** The `name` of a listed [tool], or `null` when it has none that is a string. */
private fun nameOf(tool: JsonObject): String? = (tool["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The computer's tools in mode A: a [RemoteTool] for each of [phoneTools] of
 * [built] (checked with [checkSameBuild] first), calling [client], then [built]'s `end_not_done`,
 * which runs here. Nothing else: no `ask_user`, no `request_confirmation`.
 */
internal fun remoteTools(
    built: List<Tool>,
    client: McpClient,
    run: RemoteRun,
    waitForUserMs: Long,
): List<Tool> =
    phoneTools(built).map { RemoteTool(it, client, run, waitForUserMs) } + built.single { it.def.name == END_NOT_DONE }

/**
 * The setup of the computer's task [taskId] in mode A: [model] told [INSTRUCTIONS],
 * [tools] (from [remoteTools]), [PassThroughPolicy] with [parts]' intents (the computer has no
 * screen, so they are for the log only), no screen, at most [steps] steps per turn. The
 * interceptors are [parts]', with no retry of a failed request: a rate limit or a quota
 * ([STOPPING]) is told to [stop] and fails the turn, whatever the server said to wait.
 */
@Suppress("LongParameterList") // The task's, the run's and the batch's parts, all named at the call site.
internal fun remoteSetup(
    taskId: TaskId,
    files: SessionFiles,
    model: ChatModel,
    parts: ProductAssembly,
    tools: List<Tool>,
    steps: Int,
    stop: (ModelError) -> Unit,
    clock: Clock = Clock.System,
): AgentSetup {
    val registry = ToolRegistry(tools, listOf(ToolGroup.PHONE, ToolGroup.GENERAL))
    val recovery = listOf(RetryInterceptor(maxRetries = 0), StopOnLimit(stop), ReasoningDropRecovery())
    return AgentSetup(
        taskId = taskId,
        files = files,
        plan = RequestPlan(model, INSTRUCTIONS, registry.manifest),
        registry = registry,
        policy = PassThroughPolicy,
        intents = parts.intents,
        screen = null,
        clock = clock,
        config = parts.loop.copy(maxStepsPerTurn = steps),
        interceptors = parts.interceptors.copy(requestError = recovery),
    )
}

/** Fails a request that met [STOPPING] and tells [stop]; passes anything else on. */
internal class StopOnLimit(
    private val stop: (ModelError) -> Unit,
) : Interceptor<RequestFailure, Recovery> {
    override suspend fun intercept(
        input: RequestFailure,
        chain: Chain<RequestFailure, Recovery>,
    ): Recovery {
        if (input.error.kind !in STOPPING) return chain.proceed(input)
        stop(input.error)
        return Recovery.Fail
    }
}

/** The failures that stop the batch at once: no request is sent again after them. */
internal val STOPPING: Set<ModelErrorKind> = setOf(ModelErrorKind.RATE_LIMITED, ModelErrorKind.QUOTA_EXCEEDED)

private const val HAND_TO_USER = "hand_to_user"

/** The tool that ends a task as not done, the one tool that runs on the computer in mode A. */
internal const val END_NOT_DONE: String = "end_not_done"
