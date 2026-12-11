@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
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
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** The refusals of the computer's calls, each in the audit file before it is answered (ADR §2). */
class ClientAuditTest {
    private val texts = ClientTexts()

    @TempDir
    lateinit var root: Path

    /** Tasks on [audit] that open none: every call here is refused. */
    private fun TestScope.owner(audit: McpAudit) =
        ClientTasks(ClientLauncher { error("no task opens while paused or closed") }, backgroundScope, audit)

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
    fun `a call while the phone's task slot is taken is audited, refused, and opens nothing`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            rig.slotTaken = true
            assertAudited(rig, 1, ran(rig, tap(1)), RefusalText.BUSY, null)
            assertEquals(emptyList<ClientLaunch>(), rig.launches)
            assertEquals(null, rig.tasks.latest.value, "no run to show")

            rig.slotTaken = false
            assertEquals("点了", ran(rig, tap(2)).result().text(), "once the slot is free, the next call opens a task")
            assertEquals(1, rig.launches.size)
            rig.slotTaken = true
            assertEquals("点了", ran(rig, tap(3)).result().text(), "the computer's own task holds the slot")
            assertEquals(1, audited(rig).size)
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

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `one audit for a storage keeps every server's lines, a closed one's late refusal included`() =
        runTest {
            val storage = FileStoragePort(root)
            val audit = McpAudit(storage)
            val first = owner(audit)
            first.pause()
            val one = first.submit(tap(1)).answer()
            first.close()
            val second = owner(audit)
            second.pause()
            val two = second.submit(tap(2)).answer()
            val three = first.submit(tap(3)).answer()
            val four = second.submit(tap(4)).answer()
            assertEquals(
                listOf(texts.paused, texts.paused, texts.notRun, texts.paused),
                listOf(one, two, three, four).map { it.result().text() },
            )
            assertEquals(listOf(1L, 2L, 3L, 4L), ids(storage.read(AUDIT_PATH)), "every answer sent has its line")
            audit.close()
        }

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `two servers on one audit, refusing in turn past a rewrite of the file, lose no line`() =
        runTest {
            val storage = FileStoragePort(root)
            val audit = McpAudit(storage, maxLines = 10)
            val servers = List(2) { owner(audit).also { server -> server.pause() } }
            for (id in 1..25) {
                val answer = servers[id % 2].submit(tap(id)).answer()
                assertEquals(texts.paused, answer.result().text())
            }
            val ids = ids(storage.read(AUDIT_PATH))
            assertTrue(ids.size in 10..20, "${ids.size} lines kept")
            assertEquals((25L - ids.size + 1..25L).toList(), ids, "the last lines, none missing")
            audit.close()
        }

    @Test
    fun `the audit's owner closes it, closing the tasks does not, and a closed audit sends no refusal`() =
        runTest {
            val storage = InMemoryStoragePort()
            val audit = McpAudit(storage)
            val tasks = owner(audit)
            tasks.pause()
            assertEquals(
                texts.paused,
                tasks
                    .submit(tap(1))
                    .answer()
                    .result()
                    .text(),
            )
            assertEquals(1, storage.openAppenders)
            tasks.close()
            assertEquals(
                texts.notRun,
                tasks
                    .submit(tap(2))
                    .answer()
                    .result()
                    .text(),
                "audited after closing",
            )
            assertEquals(1, storage.openAppenders, "the tasks do not own the audit")
            audit.close()
            assertEquals(0, storage.openAppenders, "its owner closed it")
            assertEquals(INTERNAL_ERROR, tasks.submit(tap(3)).answer(), "no line, so no text")
            audit.close()
            assertEquals(listOf(1L, 2L), ids(storage.read(AUDIT_PATH)))
            assertEquals(0, storage.openAppenders)
        }

    /** The request ids of the audit file [bytes], in order. */
    private fun ids(bytes: ByteArray?): List<Long> =
        bytes
            ?.decodeToString()
            .orEmpty()
            .lines()
            .filter { it.isNotEmpty() }
            .map {
                Json
                    .parseToJsonElement(it)
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.content
                    .toLong()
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
        const val PROBE_TIMEOUT_S = 30L
    }
}
