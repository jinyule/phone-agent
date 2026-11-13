@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The refusals of the computer's calls, each in the audit file before it is answered (ADR §2). */
class ClientAuditTest {
    private val texts = ClientTexts()

    /** A WRITE tool `phone_tap`, held at [gate]. */
    private fun taps(gate: CompletableDeferred<Unit> = CompletableDeferred(Unit)) =
        FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to INTEGER)) { _, _ ->
            gate.await()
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
    fun `a full queue and a pause are audited before they are answered, each line naming the text sent`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)), config = ClientConfig(queueLimit = 1))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()
            val marked =
                call(
                    "phone_tap",
                    3,
                    buildJsonObject {
                        put("n", 3)
                        put("reason", MARK)
                    },
                )
            val full = answeredNow(rig.tasks.submit(marked))
            assertAudited(rig, 3, full, RefusalText.QUEUE_FULL, "pc-1")

            rig.tasks.pause()
            runCurrent()
            first.await()
            assertAudited(rig, 2, queued.await(), RefusalText.PAUSED, "pc-1")
            assertAudited(rig, 4, ran(rig, tap(4)), RefusalText.PAUSED, null)
            assertEquals(3, audited(rig).size, "a line for each refusal, none for what ran")
            assertFalse(MARK in rig.storage.text(AUDIT_PATH.value), "no arguments")
            gate.complete(Unit)
        }

    @Test
    fun `a task closing is audited for what was queued and what comes later`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()
            rig.tasks.close()
            runCurrent()
            first.await()
            assertAudited(rig, 2, queued.await(), RefusalText.NOT_RUN, "pc-1")
            assertAudited(rig, 3, ran(rig, tap(3)), RefusalText.NOT_RUN, null)
            gate.complete(Unit)
        }

    @Test
    fun `a refusal is answered only once its audit line is written`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            rig.tasks.pause()
            val refused = rig.tasks.submit(tap(1))
            val written = CompletableDeferred<Unit>()
            rig.storage.beforeAppend = { written.await() }
            val answer = async { refused.answer() }
            runCurrent()
            assertFalse(answer.isCompleted, "waiting for its line")
            assertEquals(emptyMap<JsonElement, JsonObject>(), audited(rig))
            written.complete(Unit)
            runCurrent()
            assertAudited(rig, 1, answer.await(), RefusalText.PAUSED, null)
        }

    @Test
    fun `a refusal whose audit line cannot be written is an internal error, its text not sent`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            rig.tasks.pause()
            rig.storage.failing += AUDIT_PATH.value
            assertEquals(INTERNAL_ERROR, ran(rig, tap(1)))
            rig.storage.failing.clear()
            assertAudited(rig, 2, ran(rig, tap(2)), RefusalText.PAUSED, null)
        }

    /** The audit file's lines, by request id. */
    private suspend fun audited(rig: ClientRig): Map<JsonElement, JsonObject> =
        rig.storage
            .read(AUDIT_PATH)
            ?.decodeToString()
            .orEmpty()
            .lines()
            .filter { it.isNotEmpty() }
            .map { Json.parseToJsonElement(it).jsonObject }
            .associateBy { it.getValue("id") }

    /** That [sent], the answer to request [id] of `phone_tap`, is [text] and follows from its audit line. */
    private suspend fun assertAudited(
        rig: ClientRig,
        id: Long,
        sent: ClientAnswer,
        text: RefusalText,
        task: String?,
    ) {
        val line = audited(rig).getValue(JsonPrimitive(id))
        assertEquals(listOf("time", "id", "tool", "text", "taskId"), line.keys.toList())
        assertEquals(JsonPrimitive("phone_tap"), line["tool"])
        assertEquals(JsonPrimitive(task), line["taskId"])
        val key = line.getValue("text").jsonPrimitive.content
        val named = RefusalText.entries.single { it.key == key }
        assertEquals(text, named)
        assertEquals(named.of(texts), sent.result().text(), "the text sent follows from the line")
    }

    private companion object {
        val INTEGER = buildJsonObject { put("type", "integer") }
        val INTERNAL_ERROR = ClientAnswer.Failed(JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))
        const val MARK = "MARK_AUDIT_ARGUMENT"
    }
}
