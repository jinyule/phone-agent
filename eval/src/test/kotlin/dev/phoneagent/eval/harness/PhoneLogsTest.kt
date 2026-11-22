package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.AppDir
import dev.phoneagent.eval.device.AppFile
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.RunAsLs
import dev.phoneagent.eval.device.RunAsTar
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The app's logs pulled with run-as: a task's session found by its header, and the audit log. */
class PhoneLogsTest {
    private val adb = FakeAdb()
    private val logs = PhoneLogs(adb)

    @Test
    fun `the sessions are the directories run-as lists, none before the first`() {
        adb.answer(LS, out("s-1\ns-2\n"), out("", exit = 1, stderr = "ls: files/sessions: No such file or directory"))
        assertEquals(setOf(SessionId("s-1"), SessionId("s-2")), logs.sessions())
        assertEquals(emptySet<SessionId>(), logs.sessions())
        val broken = FakeAdb()
        broken.answer(LS, out("", exit = 1, stderr = "run-as: package not debuggable: dev.phoneagent"))
        assertThrows<AdbException> { PhoneLogs(broken).sessions() }
        broken.answer(LS, "s-1\n../up\n")
        assertThrows<AdbException> { PhoneLogs(broken).sessions() }
    }

    @Test
    fun `a task's session is the new one whose header names it`() {
        adb.answer(LS, "old\nnew-a\nnew-b\nnew-c\n")
        adb.answer(line(RunAsTar(AppFile.Session(SessionId("new-a")))), bytes(session("new-a", "other-task")))
        adb.answer(
            line(RunAsTar(AppFile.Session(SessionId("new-b")))),
            bytes(tar(entry("sessions/new-b/session.jsonl", data = "not json\n".toByteArray()))),
        )
        adb.answer(line(RunAsTar(AppFile.Session(SessionId("new-c")))), bytes(session("new-c", TASK.value)))
        val files = logs.session(TASK, before = setOf(SessionId("old")))
        assertEquals(setOf("session.jsonl", "blobs/b.png"), files?.keys)
        assertArrayEquals(byteArrayOf(1, 2), files?.getValue("blobs/b.png"))
        assertEquals(
            listOf(LS) + listOf("new-a", "new-b", "new-c").map { line(RunAsTar(AppFile.Session(SessionId(it)))) },
            adb.lines,
        )
        assertNull(
            PhoneLogs(
                adb,
            ).session(
                TASK,
                before = setOf(SessionId("new-c"), SessionId("new-a"), SessionId("new-b"), SessionId("old")),
            ),
        )
    }

    @Test
    fun `the audit log is read from its tar once its directory lists it, none before the server wrote one`() {
        adb.answer(
            LS_MCP,
            out("", exit = 1, stderr = "ls: files/mcp: No such file or directory"),
            out("token\n"),
            out("audit.jsonl\ntoken\n"),
        )
        adb.answer(AUDIT, bytes(tar(entry("mcp/audit.jsonl", data = "{}\n".toByteArray()))))
        assertNull(logs.audit())
        assertNull(logs.audit())
        assertEquals("{}\n", logs.audit()?.decodeToString())
        assertEquals(listOf(LS_MCP, LS_MCP, LS_MCP, AUDIT), adb.lines)
    }

    @Test
    fun `a listed audit log whose tar fails or holds no log, or a directory that cannot be listed, is an error`() {
        // exec-out exits 0 whatever tar does, and puts what tar prints on stderr into stdout.
        val tars =
            listOf(
                out("tar: mcp/audit.jsonl: Permission denied\n"),
                bytes(tar(entry("mcp/other.jsonl", data = "{}\n".toByteArray()))),
            )
        for (output in tars) {
            val fake = FakeAdb()
            fake.answer(LS_MCP, "audit.jsonl\n")
            fake.answer(AUDIT, output)
            assertThrows<HarnessException> { PhoneLogs(fake).audit() }
        }
        val broken = FakeAdb()
        broken.answer(LS_MCP, out("", exit = 1, stderr = "run-as: package not debuggable: dev.phoneagent"))
        assertThrows<AdbException> { PhoneLogs(broken).audit() }
        assertEquals(listOf(LS_MCP), broken.lines)
    }

    private companion object {
        fun bytes(stdout: ByteArray): AdbOutput = AdbOutput(0, stdout, "")

        val TASK = TaskId("t-phone-1")
        val LS = line(RunAsLs(AppDir.SESSIONS))
        val LS_MCP = line(RunAsLs(AppDir.MCP))
        val AUDIT = line(RunAsTar(AppFile.McpAudit))

        fun session(
            id: String,
            task: String,
        ): ByteArray {
            val header =
                SessionHeader(
                    version = SessionFormat.CURRENT_VERSION,
                    sessionId = SessionId(id),
                    taskId = TaskId(task),
                    createdAt = 0,
                )
            val log = SessionCodec().encodeHeader(header) + "\n"
            return tar(
                entry("sessions/$id/", '5'),
                entry("sessions/$id/session.jsonl", data = log.toByteArray()),
                entry("sessions/$id/blobs/b.png", data = byteArrayOf(1, 2)),
            )
        }
    }
}
