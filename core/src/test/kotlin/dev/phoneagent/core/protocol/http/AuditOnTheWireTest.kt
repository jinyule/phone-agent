package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.AUDIT_PATH
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.ClientRig
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.core.testing.FakeTool
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** The audit file of refusals as the server's own connections write it, on a real file. */
class AuditOnTheWireTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `clients that leave as soon as they call while paused leave the file within its bound`() =
        runTest {
            val storage = FileStoragePort(root)
            val tasks =
                ClientTasks(ClientLauncher { error("paused") }, backgroundScope, storage, ClientConfig(auditLines = 10))
            tasks.pause()
            val rig = HttpRig(this, ClientRig(this, listOf(FakeTool("phone_tap"))))
            rig.submit = { tasks.submit(it) }
            val (first, opened) = rig.connect(backgroundScope)
            first.send(Http.call("phone_tap", id = 100))
            opened.join()
            assertTrue(tasks.texts.paused in first.written, "answered in full: the audit file is open")
            repeat(CALLS) { n ->
                val (connection, job) = rig.connect(backgroundScope)
                connection.send(Http.call("phone_tap", id = n + 1))
                connection.end()
                job.join()
            }
            val lines = storage.read(AUDIT_PATH)!!.decodeToString().count { it == '\n' }
            assertTrue(lines <= 20, "$lines lines after ${CALLS + 1} refusals, twice the 10 kept is 20")
        }
}

private const val CALLS = 40
private const val PROBE_TIMEOUT_S = 60L
