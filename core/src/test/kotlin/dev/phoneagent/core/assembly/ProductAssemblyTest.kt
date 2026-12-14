@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.assembly

import dev.phoneagent.core.agent.Interceptors
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.agent.OverflowPrune
import dev.phoneagent.core.agent.PressurePrune
import dev.phoneagent.core.agent.PruneConfig
import dev.phoneagent.core.agent.PruneTexts
import dev.phoneagent.core.agent.ReasoningDropRecovery
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.agent.awaitStopped
import dev.phoneagent.core.agent.text
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.policy.rules.Refusal
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.screen.ScreenFormatConfig
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.PolicyRulesRecorded
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.snapshot
import dev.phoneagent.core.testing.Screens.under
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tools.PhaseOneTools
import dev.phoneagent.core.tools.SystemPrompt
import dev.phoneagent.core.tools.ToolsConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import dev.phoneagent.core.testing.call as toolCall

/**
 * The product assembly (phase1 §2.1 `assembly`): one way to build the agent, shared by the app and
 * session replay. Its screen parts come from one format and the main model's vision, and every run
 * records the rules it judges with.
 */
class ProductAssemblyTest {
    private fun model(
        vision: Boolean,
        contextTokens: Int = 200_000,
        protocol: ModelProtocol = FakeChatModel.INFO.protocol,
    ): FakeChatModel =
        FakeChatModel(
            info =
                FakeChatModel.INFO.copy(
                    protocol = protocol,
                    capabilities = ModelCapabilities(tools = true, vision = vision, contextTokens = contextTokens),
                ),
        )

    @Test
    fun `the session's parts are the product's tools, prompt, policy and loop configuration`() {
        val loop = LoopConfig(maxStepsPerTurn = 12)
        val tools = ToolsConfig(observeTimeoutMs = 9_000)
        val model = model(vision = false)
        val assembly = assemble(model, PRODUCT.copy(tools = tools, loop = loop))

        val expected = PhaseOneTools.create(assembly.presenter, tools)
        assertEquals(expected.map { it.def }, assembly.registry.tools.map { it.def })
        assertEquals(listOf(ToolGroup.PHONE, ToolGroup.GENERAL), assembly.registry.expandedGroups)
        assertEquals(14, assembly.registry.manifest.size, "every phase-1 tool is visible")
        assertEquals(9_000, assembly.registry["phone_observe"]?.timeoutMs, "the tools' configuration")
        assertSame(model, assembly.plan.model)
        assertEquals(SystemPrompt.BLOCKS, assembly.plan.system)
        assertEquals(assembly.registry.manifest, assembly.plan.tools)
        assertEquals(
            Interceptors().copy(preStep = emptyList(), requestError = emptyList()),
            assembly.interceptors.copy(preStep = emptyList(), requestError = emptyList()),
            "the other interception points run the defaults",
        )

        val setup = assembly.setup(LoopHarness.TASK, files(), screen = null, surfaces = null, apps = null)
        assertSame(assembly.policy, setup.policy)
        assertSame(assembly.intents, setup.intents)
        assertSame(assembly.registry, setup.registry)
        assertSame(assembly.plan, setup.plan)
        assertSame(assembly.interceptors, setup.interceptors)
        assertEquals(loop, setup.config)
        assertEquals(assembly.policyRules, setup.rules)
    }

    @Test
    fun `the interceptors are the defaults with client pruning at the main model's window`() {
        val prune = PruneConfig(keepImages = 2, keepScreens = 5)
        for (window in listOf(50_000, 1_000_000)) {
            val interceptors = assemble(model(vision = false, window), PRODUCT.copy(prune = prune)).interceptors

            assertEquals(listOf(PressurePrune::class), interceptors.preStep.map { it::class }, "window $window")
            val pressure = interceptors.preStep.single() as PressurePrune
            assertEquals(window * 3 / 5, pressure.pruneAboveTokens, "60 % of the main model's window")
            assertEquals(
                listOf(RetryInterceptor::class, ReasoningDropRecovery::class, OverflowPrune::class),
                interceptors.requestError.map { it::class },
                "failed requests are retried, then a stale thinking signature is recovered from, then an overflow",
            )
            assertSame(prune, pressure.config)
            assertSame(prune, (interceptors.requestError.last() as OverflowPrune).config)
        }
        val defaults = assemble(model(vision = false), PRODUCT).interceptors
        assertEquals(PruneConfig(), (defaults.preStep.single() as PressurePrune).config)
        assertEquals(PruneConfig(), (defaults.requestError.last() as OverflowPrune).config)
    }

    /** How the turn of a task assembled with [retries] ended, and how many requests it sent. */
    private suspend fun TestScope.turnWith(
        retries: Int,
        model: FakeChatModel,
    ): Pair<TurnEndReason, Int> {
        val loop = AssembledLoop(this, model, screen = null, PRODUCT.copy(retries = retries))
        loop.start().followup(text("去办"))
        advanceUntilIdle()
        return loop
            .events()
            .filterIsInstance<TurnEnded>()
            .single()
            .reason to model.requests.size
    }

    @Test
    fun `a failed request is retried within its step as many times as the product says, and not at all at 0`() =
        runTest {
            fun limited() =
                FakeChatModel()
                    .fails(ModelError.RateLimited(1_000))
                    .fails(ModelError.RateLimited(1_000))
                    .answers("好")
            assertEquals(TurnEndReason.COMPLETED to 3, turnWith(2, limited()))
            assertEquals(TurnEndReason.FAILED to 2, turnWith(1, limited()))
            assertEquals(TurnEndReason.FAILED to 1, turnWith(0, limited()))
        }

    @Test
    fun `every model request of the product has a total deadline unless told otherwise`() {
        val loop = assemble(model(vision = false), PRODUCT).loop
        assertEquals(600_000L, loop.modelRequestDeadlineMs)
        assertEquals(LoopConfig.DEFAULT_MODEL_REQUEST_DEADLINE_MS, loop.modelRequestDeadlineMs)
    }

    @Test
    fun `the product retries five times unless told otherwise, and never a negative number of times`() {
        assertEquals(RetryInterceptor.DEFAULT_MAX_RETRIES, PRODUCT.retries)
        assertEquals(5, PRODUCT.retries)
        val negative = assertThrows<IllegalArgumentException> { PRODUCT.copy(retries = -1) }
        assertEquals("retries must be >= 0, got -1", negative.message)
        PRODUCT.copy(retries = 0)
    }

    @Test
    fun `an assembled task prunes once a reply reaches 60 percent of the main model's window`() =
        runTest {
            val observe = """{"reason":"看"}"""

            fun look(
                id: String,
                inputTokens: Int,
            ) = ChatResponse(listOf(call(id, "phone_observe", observe)), StopReason.TOOL_USE, Usage(inputTokens, 1))
            // 60 % of a 2 000-token window: c2's reply reaches it, so the step after c2 prunes.
            val model =
                model(vision = false, contextTokens = 2_000, protocol = ModelProtocol.OPENAI_RESPONSES)
                    .replies(look("c1", 100))
                    .replies(look("c2", 1_200))
                    .answers("好")
            val screen = ScriptedScreen(*(1..2).map { Screens.CHAT.copy(id = SnapshotId("s$it")) }.toTypedArray())
            val ran = AssembledLoop(this, model, screen, PRODUCT.copy(prune = PruneConfig(keepScreens = 1))).ran()

            val events = ran.events()
            assertEquals(
                listOf(CompactionStarted(CompactionTrigger.PRESSURE, 1_200)),
                events.filterIsInstance<CompactionStarted>(),
            )
            val sent =
                model.requests
                    .last()
                    .messages
                    .flatMap { it.parts }
                    .filterIsInstance<Part.ToolResult>()
            assertEquals(listOf(Part.Text(PruneTexts().screenOmitted)), sent.first().parts, "s1's page was pruned")
        }

    @Test
    fun `a guessed main model window prunes at 60 percent of the smaller of it and the guessed window`() {
        // Each cell: the main model's window and the config; then the window pruning counts from.
        val guessed = PRODUCT.copy(windowGuessed = true)
        val cells =
            listOf(
                128_000 to PRODUCT,
                128_000 to guessed,
                128_000 to guessed.copy(guessedWindowTokens = 50_000),
                20_000 to guessed,
                32_000 to guessed,
            )
        val seen =
            cells.map { (window, config) ->
                val assembly = assemble(model(vision = false, contextTokens = window), config)
                val pressure = assembly.interceptors.preStep.single() as PressurePrune
                listOf(assembly.pruneWindowTokens, pressure.pruneAboveTokens)
            }
        assertEquals(
            listOf(
                listOf(128_000, 76_800),
                listOf(32_000, 19_200),
                listOf(50_000, 30_000),
                listOf(20_000, 12_000),
                listOf(32_000, 19_200),
            ),
            seen,
        )
        assertEquals(32_000, PRODUCT.guessedWindowTokens)
        assertFalse(PRODUCT.windowGuessed)
    }

    @Test
    fun `a guessed window too small to prune at is refused when the config is made`() {
        val small =
            assertThrows<IllegalArgumentException> { PRODUCT.copy(guessedWindowTokens = MIN_CONTEXT_TOKENS - 1) }
        assertEquals(
            "guessedWindowTokens must be >= $MIN_CONTEXT_TOKENS, got ${MIN_CONTEXT_TOKENS - 1}",
            small.message,
        )
        val smallest = PRODUCT.copy(guessedWindowTokens = MIN_CONTEXT_TOKENS, windowGuessed = true)
        assertEquals(MIN_CONTEXT_TOKENS, assemble(model(vision = false), smallest).pruneWindowTokens)
    }

    @Test
    fun `a main model window too small to prune at fails the assembly loudly`() {
        val small =
            assertThrows<IllegalArgumentException> {
                assemble(model(vision = false, contextTokens = MIN_CONTEXT_TOKENS - 1), PRODUCT)
            }
        assertEquals("contextTokens must be >= $MIN_CONTEXT_TOKENS, got ${MIN_CONTEXT_TOKENS - 1}", small.message)
        assemble(model(vision = false, contextTokens = MIN_CONTEXT_TOKENS), PRODUCT)
    }

    @Test
    fun `vision comes from the main model alone and reaches the screen text and the tools`() {
        val sparse = Screens.CHAT.copy(quality = TreeQuality.SPARSE)
        for (vision in listOf(true, false)) {
            val assembly = assemble(model(vision), PRODUCT)
            assertEquals(vision, assembly.presenter.vision, "vision=$vision")
            assertEquals(vision, "截图" in assembly.presenter.page(sparse, SnapshotDetail.BRIEF), "vision=$vision")
        }
    }

    @Test
    fun `the screen port's analyzer and the model's screen text follow the one format`() {
        // With one absorbed piece at most, the row absorbs neither text: the change is e32's own line.
        val click = setOf(ElementState.CLICKABLE)
        val notes = (1..3).map { el("e$it", ElementRole.TEXT, "说明 $it", box(40, it * 100, 960, it * 100 + 40)) }
        val row =
            listOf(
                el("e30", ElementRole.BUTTON, null, box(0, 600, 999, 660), click),
                el("e31", ElementRole.TEXT, "订单 A", box(40, 610, 400, 650)).under("e30"),
            )
        val before = snapshot("s1", notes + row + badge("待付款"))
        val after = snapshot("s2", notes + row + badge("已发货"))

        fun changeShown(format: ScreenFormatConfig): String {
            val assembly = assemble(model(vision = true), PRODUCT.copy(format = format))
            val diff = assembly.analyzer.diff(before, after)
            return assembly.presenter.afterAction(ActionOutcome(Status.Ok, Effect.CHANGED, after, diff), before.id).text
        }

        assertEquals(
            "screen s2 · 与 s1 相比的变化（其余不变）\n~ @e32 \"已发货\"",
            changeShown(ScreenFormatConfig(absorbMaxPieces = 1)),
        )
        assertEquals(
            "screen s2 · 与 s1 相比的变化（其余不变）\n~ @e30 按钮 \"订单 A · 已发货\" (499,630)",
            changeShown(ScreenFormatConfig()),
        )
    }

    private fun badge(text: String) = el("e32", ElementRole.TEXT, text, box(600, 610, 960, 650)).under("e30")

    @Test
    fun `the rules every run records are the version and every threshold the policy judges with`() {
        val tuning = PolicyTuning(labelMax = 14, maxDepth = 60)
        val rules = assemble(model(vision = false), PRODUCT.copy(tuning = tuning)).policyRules

        assertEquals(PolicyTuning.RULES_VERSION, rules.rulesVersion)
        assertEquals(TUNING_FIELDS, rules.tuning.keys.toList(), "every field, defaults included, in order")
        assertEquals(
            14,
            rules.tuning
                .getValue("labelMax")
                .jsonPrimitive.int,
        )
        assertEquals(
            60,
            rules.tuning
                .getValue("maxDepth")
                .jsonPrimitive.int,
        )
        assertEquals(tuning.byName(), rules.tuning.mapValues { (_, value) -> value.jsonPrimitive.int })
        val defaults = assemble(model(vision = false), PRODUCT).policyRules.tuning
        assertEquals(PolicyTuning().byName(), defaults.mapValues { (_, value) -> value.jsonPrimitive.int })
    }

    @Test
    fun `phone_swipe refuses a tap by the slop the policy judges presses with`() =
        runTest {
            val args = """{"x1":500,"y1":500,"x2":540,"y2":500,"durationMs":300}"""
            val wide = assemble(model(vision = false), PRODUCT.copy(tuning = PolicyTuning(pressSlop = 50))).registry
            val usual = assemble(model(vision = false), PRODUCT).registry
            val refused = checkNotNull(wide["phone_swipe"]).execute(toolCall("phone_swipe", args), FakeContext())
            val swiped = checkNotNull(usual["phone_swipe"]).execute(toolCall("phone_swipe", args), FakeContext())
            assertEquals(ToolStatus.INVALID_ARGS, refused.status)
            assertEquals(ToolStatus.OK, swiped.status)
        }

    @Test
    fun `the policy judges with the tuning the run records`() =
        runTest {
            suspend fun observed(tuning: PolicyTuning): AssembledLoop {
                val model = model(vision = false).calls(call("c0", "phone_observe")).answers("好")
                return AssembledLoop(this, model, ScriptedScreen(Screens.CHAT), PRODUCT.copy(tuning = tuning)).ran()
            }
            val unreadable = Refusal.UNREADABLE_SCREEN.hint
            val read = observed(PolicyTuning()).resultOf("c0").text()
            assertFalse(unreadable in read, read)
            assertTrue("张三" in read, read)

            val few = observed(PolicyTuning(maxElements = 1))
            val withheld = few.resultOf("c0").text()
            assertTrue(unreadable in withheld, withheld)
            assertFalse("张三" in withheld, withheld)
            val recorded =
                few
                    .events()
                    .filterIsInstance<PolicyRulesRecorded>()
                    .single()
                    .tuning
            assertEquals(1, recorded.getValue("maxElements").jsonPrimitive.int)
        }

    @Test
    fun `an assembled task records its rules first, and again when it is resumed`() =
        runTest {
            val harness = AssembledLoop(this, FakeChatModel().answers("好了"), ScriptedScreen(Screens.CHAT))
            val rules = harness.assembly.policyRules
            val loop = harness.start()
            assertEquals(listOf<SessionEvent>(LoopHarness.ATTENDED, rules), harness.events())
            loop.stop(StopCause.USER)
            loop.awaitStopped()
            harness.resume()
            assertEquals(rules, harness.events().last())
            assertEquals(2, harness.events().count { it is PolicyRulesRecorded })
        }

    @Test
    fun `invalid own names fail the assembly loudly`() {
        assertThrows<IllegalArgumentException> {
            assemble(
                model(vision = false),
                PRODUCT.copy(ownPackages = emptySet()),
            )
        }
        assertThrows<IllegalArgumentException> { assemble(model(vision = false), PRODUCT.copy(ownLabels = setOf(" "))) }
    }

    private fun files() = SessionFiles(InMemoryStoragePort(), StoragePath("sessions/s1"))

    private companion object {
        /** `PolicyTuning`'s fields in declaration order (policy-rules §8). */
        val TUNING_FIELDS =
            listOf(
                "labelMax",
                "contextMax",
                "shortText",
                "totalTextMax",
                "labelRead",
                "titleBand",
                "clearNear",
                "rowSwipeMin",
                "rowMinWidth",
                "carouselMax",
                "pressSlop",
                "maxElements",
                "maxScreenText",
                "maxDepth",
                "totalsRead",
                "longPressMs",
                "longPressMarginMs",
                "gestureFrameMs",
                "unknownReachCells",
            )
    }
}
