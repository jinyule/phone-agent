@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.TokenStatsKey
import dev.phoneagent.core.session.TokenTally
import dev.phoneagent.core.session.tokenStats
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The token statistics (`tokenStats`, phase1 §3.9 rule 5) of a task a computer drives: every
 * request the log records is a main request of the driver's own provider and model, whose
 * `request/header` says [ModelProtocol.EXTERNAL]; the driver reports no usage, so each reply counts
 * as one that reported none (never as a zero-token one), and a request the phone stops while the
 * driver waits for the computer's next call is not counted, since the driver shows no text first.
 */
class ClientTokenStatsTest {
    private val tool =
        FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to FakeTool.INTEGER)) { _, _ ->
            ToolResult.ok("点了")
        }

    private fun tap(n: Int) =
        call(
            "phone_tap",
            n.toLong(),
            buildJsonObject {
                put("n", n)
                put("reason", "点第 $n 个")
            },
        )

    private suspend fun TestScope.ran(
        rig: ClientRig,
        n: Int,
    ): ClientAnswer {
        val answer = async { rig.tasks.submit(tap(n)).answer() }
        runCurrent()
        return answer.await()
    }

    /** The one row a computer's task may have: main requests of the driver itself. */
    private fun ClientRig.driverKey(): TokenStatsKey {
        val info = models.single().info
        assertEquals(ModelProtocol.EXTERNAL, info.protocol)
        return TokenStatsKey(RequestKind.MAIN, info.provider, info.model)
    }

    private suspend fun ClientRig.stats(n: Int = 1): Map<TokenStatsKey, TokenTally> =
        tokenStats(SessionStore.read(files(n)).records)

    /** The driver, but its second request is refused, as the driver refuses a request it did not prepare. */
    private class RefusesSecond(
        private val driver: ChatModel,
    ) : ChatModel by driver {
        private var requests = 0

        override suspend fun complete(
            request: ChatRequest,
            onDelta: (Delta) -> Unit,
        ): ChatResponse {
            requests += 1
            if (requests == 2) throw ModelError.InvalidRequest(null, "the second request")
            return driver.complete(request, onDelta)
        }
    }

    @Test
    fun `each reply of a computer's task counts as one that reported no usage, under the driver`() =
        runTest {
            val rig = ClientRig(this, listOf(tool))
            ran(rig, 1)
            ran(rig, 2)
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()
            val stats = rig.stats()
            assertEquals(mapOf(rig.driverKey() to TokenTally(unreported = 3)), stats, "two calls and the idle end")
            assertNull(stats.getValue(rig.driverKey()).cacheHitRate)
        }

    @Test
    fun `a request the phone stops while the driver waits is not counted`() =
        runTest {
            val rig = ClientRig(this, listOf(tool))
            ran(rig, 1)
            rig.tasks.pause()
            runCurrent()
            assertEquals(mapOf(rig.driverKey() to TokenTally(unreported = 1)), rig.stats())
        }

    @Test
    fun `a request the driver refuses counts as failed, under the driver`() =
        runTest {
            val rig = ClientRig(this, listOf(tool), wrapModel = { RefusesSecond(it) })
            ran(rig, 1)
            runCurrent()
            assertEquals(mapOf(rig.driverKey() to TokenTally(unreported = 1, failed = 1)), rig.stats())
        }
}
