@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Interceptors
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.agent.PruneConfig
import dev.phoneagent.core.agent.withClientPruning
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.session.CompactionEnded
import dev.phoneagent.core.session.CompactionPrune
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Client-side pruning of old tool results (`withClientPruning`, phase1 §7.2) in a task a computer
 * drives, whose `request/header` says [ModelProtocol.EXTERNAL]: the driver reports no token counts
 * and no context overflow, so pruning added as the product assembly adds it, even at the smallest
 * window, never runs; and a prune changes nothing the computer gets, since each answer is its own
 * call's `tool/result`, not the model view `deriveMessages` builds from the log.
 */
class ClientPruningTest {
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val frame = Frame(byteArrayOf(7, 8, 9), "image/jpeg", 720, 1280, som = true)

    private val look =
        buildJsonObject {
            put("image", true)
            put("reason", "看一下")
        }

    /** Pruning at the smallest window there is (a threshold of 1 token), keeping one screenshot and one screen. */
    private val pruning =
        Interceptors().withClientPruning(MIN_CONTEXT_TOKENS, PruneConfig(keepImages = 1, keepScreens = 1))

    private fun TestScope.rig(
        interceptors: Interceptors,
        wrapModel: (ChatModel) -> ChatModel = { it },
    ) = ClientRig(
        this,
        policy = rules.engine,
        intents = rules.resolver,
        screen = ScriptedScreen(Screens.CHAT).apply { frame = this@ClientPruningTest.frame },
        config = ClientConfig(vision = true),
        toolsFor = { seeing ->
            PhaseOneTools.create(ScreenComponents(lexicon = rules.lexicon, vision = seeing).presenter)
        },
        interceptors = interceptors,
        wrapModel = wrapModel,
    )

    /** Five observes with a screenshot, one after the other: what the computer got for each. */
    private suspend fun TestScope.observes(rig: ClientRig): List<CallToolResult> =
        (1..5).map { n ->
            val answer = async { rig.tasks.submit(call("phone_observe", id = n.toLong(), arguments = look)).answer() }
            runCurrent()
            (answer.await() as ClientAnswer.Result).result
        }

    /** What the computer got with the default interceptors, each answer with its screenshot. */
    private suspend fun TestScope.unpruned(): List<JsonObject> {
        val answers = observes(rig(Interceptors()))
        assertEquals(List(5) { 1 }, answers.map { it.content.filterIsInstance<ContentBlock.Image>().size })
        return answers.map { it.toJson() }
    }

    private suspend fun ClientRig.compactions(): List<SessionEvent> =
        events().filter { it is CompactionStarted || it is CompactionPrune || it is CompactionEnded }

    /** The driver, but its third request fails with a context overflow first, as no driver's does. */
    private class OverflowOnce(
        private val driver: ChatModel,
    ) : ChatModel by driver {
        private var requests = 0

        override suspend fun complete(
            request: ChatRequest,
            onDelta: (Delta) -> Unit,
        ): ChatResponse {
            requests += 1
            if (requests == 3) throw ModelError.ContextOverflow("the third request")
            return driver.complete(request, onDelta)
        }
    }

    @Test
    fun `client pruning at the smallest window writes nothing in a task a computer drives`() =
        runTest {
            val expected = unpruned()
            val rig = rig(pruning)
            assertEquals(expected, observes(rig).map { it.toJson() })
            assertEquals(emptyList<SessionEvent>(), rig.compactions())
            assertEquals(
                setOf(ModelProtocol.EXTERNAL),
                rig
                    .events()
                    .filterIsInstance<RequestHeader>()
                    .map { it.protocol }
                    .toSet(),
            )
        }

    @Test
    fun `a prune in a task a computer drives changes nothing the computer gets`() =
        runTest {
            val expected = unpruned()
            val rig = rig(pruning) { OverflowOnce(it) }
            assertEquals(expected, observes(rig).map { it.toJson() })
            assertEquals(1, rig.events().count { it is CompactionPrune }, "the overflow pruned old screenshots")
        }
}
