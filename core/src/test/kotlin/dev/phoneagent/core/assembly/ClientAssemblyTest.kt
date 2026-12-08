package dev.phoneagent.core.assembly

import dev.phoneagent.core.agent.Interceptors
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.screen.TreeQualityConfig
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.tools.SystemPrompt
import dev.phoneagent.core.tools.ToolsConfig
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The computer's task, assembled from the product's parts by the product's configuration. */
class ClientAssemblyTest {
    private fun model(vision: Boolean = true): FakeChatModel =
        FakeChatModel(
            info =
                FakeChatModel.INFO.copy(
                    capabilities = ModelCapabilities(tools = true, vision = vision, contextTokens = 1_000_000),
                ),
        )

    private fun setup(
        driver: ChatModel = model(),
        config: ProductConfig = PRODUCT,
        client: ClientConfig = ClientConfig(),
    ) = assembleClient(config).setup(
        driver,
        LoopHarness.TASK,
        SessionFiles(InMemoryStoragePort(), StoragePath("sessions/pc1")),
        screen = null,
        surfaces = null,
        apps = null,
        client = client,
    )

    /** The interceptors' classes at each point, in order. */
    private fun classes(interceptors: Interceptors) =
        with(interceptors) {
            listOf(preStep, request, requestError, toolPreExecute, toolExecute, toolPostExecute, turnStopping)
                .map { point -> point.map { it::class } }
        }

    @Test
    fun `the computer is offered the phone group and hand_to_user, in manifest order`() {
        assertEquals(
            listOf(
                "phone_observe",
                "phone_apps",
                "phone_wait",
                "phone_tap",
                "phone_type",
                "phone_scroll",
                "phone_swipe",
                "phone_key",
                "phone_launch",
                "phone_intent",
                "hand_to_user",
            ),
            assembleClient(PRODUCT).listed.map { it.def.name },
        )
    }

    @Test
    fun `what is listed is what every task registers and shows its model, with the product's tool settings`() {
        val config = PRODUCT.copy(tools = ToolsConfig(observeTimeoutMs = 9_000))
        val listed = assembleClient(config).listed
        for (vision in listOf(true, false)) {
            val setup = setup(model(vision), config)
            assertEquals(listed, setup.registry.tools.map(McpTool::of), "vision $vision")
            assertEquals(setup.registry.manifest, setup.plan.tools)
            assertEquals(listed.map { it.def }, setup.plan.tools)
            assertEquals(9_000, setup.registry["phone_observe"]?.timeoutMs)
        }
    }

    @Test
    fun `the task's model is the driver and its system blocks are the instructions`() {
        val driver = model()
        val setup = setup(driver)
        assertSame(driver, setup.plan.model)
        assertEquals(McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT), setup.plan.system)
        assertEquals(McpInstructions.text(setup.plan.system), assembleClient(PRODUCT).instructions)
        assertEquals(LoopHarness.TASK, setup.taskId)
    }

    @Test
    fun `the loop takes the client's limits over the product's, with the default interceptors and no pruning`() {
        val loop = LoopConfig(maxStepsPerTurn = 12, confirmTimeoutMs = 20_000)
        val client = ClientConfig(maxSteps = 30, waitForUserMs = 90_000)
        val setup = setup(config = PRODUCT.copy(loop = loop), client = client)
        assertEquals(client.loopConfig(loop), setup.config)
        assertEquals(30, setup.config.maxStepsPerTurn)
        assertEquals(LoopConfig.DEFAULT_MODEL_REQUEST_DEADLINE_MS, loop.modelRequestDeadlineMs)
        assertEquals(null, setup.config.modelRequestDeadlineMs, "the driver's idle wait bounds its requests")
        assertEquals(classes(Interceptors()), classes(setup.interceptors))
        assertTrue(setup.interceptors.preStep.isEmpty(), "no pressure pruning")
    }

    @Test
    fun `the policy, the intents and the recorded rules are the product's`() {
        val config = PRODUCT.copy(tuning = PolicyTuning(labelMax = 13))
        val driver = model()
        val product = assemble(driver, config)
        val setup = setup(driver, config)
        assertEquals(product.policyRules, setup.rules)
        assertEquals(product.policy::class, setup.policy::class)
        assertEquals(product.intents::class, setup.intents::class)
    }

    @Test
    fun `the tools show the screen for the driver's vision`() =
        runTest {
            for (vision in listOf(true, false)) {
                val observe = setup(model(vision)).registry["phone_observe"]!!
                val result =
                    observe.execute(
                        call("phone_observe", """{"image":true}"""),
                        FakeContext(ScriptedScreen(Screens.CHAT)),
                    )
                val texts = result.content.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
                assertEquals(!vision, "当前模型不看图" in texts, "vision $vision: $texts")
            }
        }

    @Test
    fun `the screen port's analyzer is the product's, by the product's configuration`() {
        val sparse = TreeQualityConfig(minNamedElements = 50)
        val chat = Screens.CHAT

        fun quality(config: ProductConfig) =
            assembleClient(config).analyzer.quality(chat.elements, chat.surface, chat.flags)
        for (config in listOf(PRODUCT, PRODUCT.copy(quality = sparse))) {
            val product = assemble(model(), config).analyzer
            assertEquals(product.quality(chat.elements, chat.surface, chat.flags), quality(config))
            assertEquals(
                product.fingerprint(chat.pkg, chat.activity, chat.elements, null),
                assembleClient(config).analyzer.fingerprint(chat.pkg, chat.activity, chat.elements, null),
            )
        }
        assertNotEquals(quality(PRODUCT), quality(PRODUCT.copy(quality = sparse)), "the configuration is used")
    }

    @Test
    fun `invalid app names fail when the task is assembled`() {
        assertThrows<IllegalArgumentException> { assembleClient(PRODUCT.copy(ownPackages = emptySet())) }
    }
}
