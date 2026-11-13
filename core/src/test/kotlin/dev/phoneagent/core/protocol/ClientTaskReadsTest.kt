@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * How the answers of a task's calls read its log: on from where the last read stopped, each line
 * once, one read at a time.
 */
class ClientTaskReadsTest {
    /** A WRITE tool `phone_tap` that answers with the `n` it was called with. */
    private val taps =
        FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to INTEGER)) { call, _ ->
            ToolResult.ok("点了 ${call.args.getValue("n").jsonPrimitive.content}")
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

    private fun ClientAnswer.result(): CallToolResult = (this as ClientAnswer.Result).result

    private fun CallToolResult.text(): String = content.joinToString("") { (it as ContentBlock.Text).text }

    /** [call]'s answer, which must come without virtual time passing. */
    private suspend fun TestScope.ran(
        rig: ClientRig,
        call: McpOutcome.Call,
    ): ClientAnswer = answeredNow(rig.tasks.submit(call))

    /** [call]'s answer, which must be there already. */
    private suspend fun TestScope.answeredNow(call: ClientCall): ClientAnswer {
        val answer = async { call.answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    @Test
    fun `the calls of one task read each line of the log once, not the whole log per call`() =
        runTest {
            val rig = ClientRig(this, listOf(taps), replay = false)
            val calls = 30
            for (n in 1..calls) assertEquals("点了 $n", ran(rig, tap(n)).result().text())
            val log = rig.files(1).log.value
            val read = rig.storage.linesRead.getValue(log)
            val lines = rig.storage.text(log).count { it == '\n' }
            assertTrue(read <= lines, "$read lines read for $calls calls; the log has $lines")
        }

    @Test
    fun `a call's answer asked after a later call's read past its result comes from what was read`() =
        runTest {
            val rig = ClientRig(this, listOf(taps), replay = false)
            val first = rig.tasks.submit(tap(1))
            val second = rig.tasks.submit(tap(2))
            runCurrent()
            assertEquals("点了 2", answeredNow(second).result().text())
            val log = rig.files(1).log.value
            val read = rig.storage.linesRead.getValue(log)
            assertEquals("点了 1", answeredNow(first).result().text())
            assertEquals(read, rig.storage.linesRead.getValue(log), "nothing read again")
            assertEquals(
                CallToolResult.of(rig.resultRecord("mcp-1"), TaskId("pc-1")) { null },
                answeredNow(first).result(),
            )
        }

    @Test
    fun `two answers asked at once read the task's log in turn, and a later call reads on`() =
        runTest {
            val paired = Paired()
            val rig = ClientRig(this, listOf(taps), replay = false, sessionStorage = paired::over)
            val calls = listOf(rig.tasks.submit(tap(1)), rig.tasks.submit(tap(2)))
            val answers = calls.map { call -> async { call.answer() } }.awaitAll()
            assertEquals(listOf("点了 1", "点了 2"), answers.map { it.result().text() })
            assertEquals(1, paired.mostAtOnce, "one read of the log at a time")
            assertEquals("点了 3", ran(rig, tap(3)).result().text())
        }

    /**
     * Session storage whose reads from an offset, once they have their bytes, wait for a second
     * read to come in (a second of virtual time at most), so two answers reading at once overlap.
     */
    private class Paired {
        private var reads = 0
        private var active = 0
        private val second = CompletableDeferred<Unit>()

        /** The most reads from an offset under way at one time. */
        var mostAtOnce = 0
            private set

        fun over(storage: StoragePort): StoragePort =
            object : StoragePort by storage {
                override suspend fun readFrom(
                    path: StoragePath,
                    offset: Long,
                ): ByteArray? {
                    mostAtOnce = maxOf(mostAtOnce, ++active)
                    val bytes = storage.readFrom(path, offset)
                    if (++reads == 2) second.complete(Unit)
                    withTimeoutOrNull(1.seconds) { second.await() }
                    active--
                    return bytes
                }
            }
    }

    private companion object {
        val INTEGER = buildJsonObject { put("type", "integer") }
    }
}
