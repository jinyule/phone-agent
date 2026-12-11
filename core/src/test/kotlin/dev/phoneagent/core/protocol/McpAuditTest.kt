package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows

/** The audit file of refusals: what a line holds, how the file rolls over, what a failure does. */
@OptIn(ExperimentalCoroutinesApi::class)
class McpAuditTest {
    private val storage = InMemoryStoragePort()
    private var now = 1_000L
    private val audit = McpAudit(storage, Clock { now++ }, maxLines = 10)

    private fun call(
        id: Long,
        arguments: String = "看",
    ) = McpOutcome.Call(
        JsonRpcId.Numeric(id),
        McpVersion.V2026_07_28,
        "phone_tap",
        buildJsonObject { put("reason", arguments) },
        null,
        null,
    )

    private fun text(): String = storage.files[AUDIT_PATH.value]?.decodeToString().orEmpty()

    private fun ids(): List<Long> =
        text().lines().filter { it.isNotEmpty() }.map {
            Json
                .parseToJsonElement(it)
                .jsonObject
                .getValue("id")
                .jsonPrimitive.content
                .toLong()
        }

    @Test
    fun `a line holds the time, the id, the tool, the text's key and the task, never the arguments`() =
        runTest {
            assertTrue(audit.refused(call(7, "MARK_AUDIT_ARGUMENT"), RefusalText.QUEUE_FULL, TaskId("pc-1")))
            val text =
                McpOutcome.Call(
                    JsonRpcId.Text("r-8"),
                    McpVersion.V2025_11_25,
                    "phone_observe",
                    buildJsonObject {},
                    null,
                    null,
                )
            assertTrue(audit.refused(text, RefusalText.NOT_RUN, null))
            assertEquals(
                """{"time":1000,"id":7,"tool":"phone_tap","text":"queueFull","taskId":"pc-1"}""" + "\n" +
                    """{"time":1001,"id":"r-8","tool":"phone_observe","text":"notRun","taskId":null}""" + "\n",
                text(),
            )
            assertFalse("MARK_AUDIT_ARGUMENT" in text())
        }

    @Test
    fun `given no clock, a line is timed by the system's`() =
        runTest {
            val before = System.currentTimeMillis()
            assertTrue(McpAudit(storage).refused(call(7), RefusalText.PAUSED, null))
            val after = System.currentTimeMillis()
            val time =
                Json
                    .parseToJsonElement(text().trim())
                    .jsonObject
                    .getValue("time")
                    .jsonPrimitive.content
                    .toLong()
            assertTrue(time in before..after, "time $time, called between $before and $after")
        }

    @Test
    fun `past twice its lines the file keeps the last of them`() =
        runTest {
            for (id in 1L..20L) audit.refused(call(id), RefusalText.PAUSED, null)
            assertEquals((1L..20L).toList(), ids(), "up to twice the lines")
            audit.refused(call(21), RefusalText.PAUSED, null)
            assertEquals((11L..21L).toList(), ids(), "rolled over: the last ten, then the new one")
            for (id in 22L..30L) audit.refused(call(id), RefusalText.PAUSED, null)
            assertEquals((11L..30L).toList(), ids())
            audit.refused(call(31), RefusalText.PAUSED, null)
            assertEquals((21L..31L).toList(), ids())
        }

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `a line counts though its caller is cancelled once it is written, so the file keeps its bound`() =
        runTest {
            val held = Held(storage)
            val audit = McpAudit(held, Clock { now++ }, maxLines = 10)
            assertTrue(audit.refused(call(1), RefusalText.PAUSED, null))
            held.holding = true
            for (id in 2L..31L) {
                val writer = launch { audit.refused(call(id), RefusalText.PAUSED, null) }
                runCurrent()
                writer.cancelAndJoin()
            }
            val lines = text().count { it == '\n' }
            assertTrue(lines <= 20, "$lines lines after 31 written, twice the 10 kept is 20")
            assertEquals((31L - lines + 1..31L).toList(), ids(), "the last ones, in order")
        }

    @Test
    fun `a file there already is kept, its torn last line dropped, its last lines only`() =
        runTest {
            val old = (1..12).joinToString("") { """{"id":$it}""" + "\n" } + """{"id":13,"to"""
            storage.files[AUDIT_PATH.value] = old.encodeToByteArray()
            audit.refused(call(14), RefusalText.PAUSED, null)
            assertEquals((3L..12L).toList() + 14L, ids())
        }

    @Test
    fun `a line that cannot be written is reported, and the next opens the file anew`() =
        runTest {
            storage.failing += AUDIT_PATH.value
            assertFalse(audit.refused(call(1), RefusalText.PAUSED, null), "the file cannot be opened")
            storage.failing.clear()
            assertTrue(audit.refused(call(2), RefusalText.PAUSED, null))
            storage.appendFailures = 1
            assertFalse(audit.refused(call(3), RefusalText.PAUSED, null), "an append that tore the line")
            assertEquals(0, storage.openAppenders, "the failed handle is closed")
            assertTrue(audit.refused(call(4), RefusalText.PAUSED, null))
            assertEquals(listOf(2L, 4L), ids(), "the torn line dropped")
            assertEquals(1, storage.openAppenders)
        }

    /** [storage], whose appends, while [holding], write their bytes and then never return. */
    private class Held(
        private val storage: StoragePort,
    ) : StoragePort by storage {
        var holding = false

        override suspend fun openAppender(path: StoragePath): StorageAppender {
            val open = storage.openAppender(path)
            return object : StorageAppender by open {
                override suspend fun append(bytes: ByteArray) {
                    open.append(bytes)
                    if (holding) awaitCancellation()
                }
            }
        }
    }

    @Test
    fun `it keeps 10 to 10,000 lines, anything else fails where it is built`() {
        McpAudit(storage, maxLines = 10)
        McpAudit(storage, maxLines = 10_000)
        assertEquals(1_000, McpAudit.DEFAULT_LINES)
        for (lines in listOf(9, 10_001)) {
            val failure = assertThrows<IllegalArgumentException> { McpAudit(storage, maxLines = lines) }
            assertEquals("maxLines must be in 10..10000, got $lines", failure.message)
        }
    }

    @Test
    fun `each text is named by its field in the texts`() {
        val texts = ClientTexts(queueFull = "q", paused = "p", notRun = "n", busy = "b")
        assertEquals(
            mapOf("queueFull" to "q", "paused" to "p", "notRun" to "n", "busy" to "b"),
            RefusalText.entries.associate { it.key to it.of(texts) },
        )
    }
}

private const val PROBE_TIMEOUT_S = 30L
