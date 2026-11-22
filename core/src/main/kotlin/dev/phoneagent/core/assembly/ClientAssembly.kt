package dev.phoneagent.core.assembly

import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.Interceptors
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.AppCatalog
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tools.PhaseOneTools
import dev.phoneagent.core.tools.SystemPrompt
import kotlin.time.TimeSource

/**
 * The computer's task, assembled from the product's parts by the same [ProductConfig] (ADR
 * 2026-11-13-toolserver §2–3): a computer drives the phone through the MCP server and is shown
 * what the product's model would be shown, no more.
 *
 * - Tools: the phone group and `hand_to_user`, in manifest order ([listed]). The computer's model
 *   asks its own user and ends its own work, so the general tools that ask the phone's user or end
 *   the task are not offered.
 * - System blocks: the MCP instructions ([instructions]), so the task's log records what the
 *   computer was told.
 * - The loop: [ClientConfig.loopConfig] over [ProductConfig.loop], with the default interceptors
 *   only. Client pruning would rebuild the requests from a model view the computer never saw.
 * - The policy, the intents and the rules every run records, and the screen presenter for the
 *   driver's vision: the product's, as [assemble] builds them around the driver.
 */
public class ClientAssembly internal constructor(
    private val config: ProductConfig,
) {
    private val screens =
        ScreenComponents(
            config.format,
            config.quality,
            config.diff,
            PolicyRules(config.ownPackages, config.ownLabels, config.tuning).lexicon,
            vision = false,
        )

    /**
     * For the ScreenPort of a computer's task: fingerprint, tree quality and diff by
     * [ProductConfig.format], as the product's own tasks have them.
     */
    public val analyzer: SnapshotAnalyzer = screens.analyzer

    /**
     * The tools offered, as `tools/list` lists them: the definitions do not depend on the
     * presenter's vision, so they are the ones every task registers.
     */
    public val listed: List<McpTool> = offered(PhaseOneTools.create(screens.presenter, config.tools)).map(McpTool::of)

    /** The server's instructions: the text of the task's system blocks. */
    public val instructions: String = McpInstructions.text(BLOCKS)

    /**
     * The setup of task [taskId] driven by [driver] (the model `ClientLauncher.launch` is given),
     * in the session directory [files], driving [screen], handing off through [surfaces] (`null`
     * in main-display mode), with [apps] when known; its loop limits from [client].
     */
    @Suppress("LongParameterList") // The task's and the device's parts, all named at the call site.
    public fun setup(
        driver: ChatModel,
        taskId: TaskId,
        files: SessionFiles,
        screen: ScreenPort?,
        surfaces: SurfaceManager?,
        apps: AppCatalog?,
        client: ClientConfig,
        clock: Clock = Clock.System,
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ): AgentSetup {
        val product = assemble(driver, config)
        val registry = ToolRegistry(offered(product.registry.tools), product.registry.expandedGroups)
        return AgentSetup(
            taskId = taskId,
            files = files,
            plan = RequestPlan(driver, BLOCKS, registry.manifest),
            registry = registry,
            policy = product.policy,
            intents = product.intents,
            screen = screen,
            surfaces = surfaces,
            apps = apps,
            clock = clock,
            config = client.loopConfig(product.loop),
            interceptors = Interceptors(),
            timeSource = timeSource,
            rules = product.policyRules,
        )
    }
}

/**
 * Assembles the computer's task by [config], the product's. Pure. Throws
 * [IllegalArgumentException] when the app's names are invalid (`PolicyRules`).
 */
public fun assembleClient(config: ProductConfig): ClientAssembly = ClientAssembly(config)

/** The task's system blocks: the MCP intro and the product's screen format. */
private val BLOCKS = McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT)

/** Of [tools], the ones a computer is offered, in their order. */
private fun offered(tools: List<Tool>): List<Tool> =
    tools.filter { it.group == ToolGroup.PHONE || it.def.name == HAND_TO_USER }

private const val HAND_TO_USER = "hand_to_user"
