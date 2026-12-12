package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.mcp.JvmPhone
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.Task
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/** The device probe's calls of a task, against the phone's real tool server in the JVM. */
class ProbeRunnerTest {
    @TempDir
    lateinit var runs: Path

    private val phone = JvmPhone()
    private val stopped = mutableListOf<String>()
    private val time = TestTimeSource()

    @AfterEach
    fun close() = phone.close()

    private fun probe(
        task: Task,
        stop: PhoneTaskStop =
            PhoneTaskStop { id ->
                time += 4.milliseconds
                report(id).also { stopped += id.value }
            },
    ): Pair<RunOutcome, List<ProbeCall>> {
        val writer = RunWriter.create(runs, "20261123T010203Z-abc123", Redaction(listOf(JvmPhone.TOKEN)))
        val dir = writer.runDir(task.id, RunMode.A, 1)
        val runner = ProbeRunner(phone.client(), stop, writer, TEST_DEVICE, WEB_PORT, time)
        val outcome =
            runBlocking {
                time += 1.milliseconds
                runner.run(task, dir)
            }
        return outcome to calls(dir)
    }

    private fun calls(dir: Path) = probeCalls(dir.resolve(PROBE).readText())

    @Test
    fun `a task with a page of the fake server has it opened, then the screen is read brief and full`() {
        val task = appsTask("browser").copy(prompt = "打开 {{web}}/orders，再看 {{web}}/cart。")
        val (outcome, calls) = probe(task)
        val page = "http://127.0.0.1:$WEB_PORT/orders"
        assertEquals(
            listOf(
                "phone_launch" to mapOf("link" to page),
                "phone_observe" to mapOf("detail" to "brief"),
                "phone_observe" to mapOf("detail" to "full"),
            ),
            calls.map { it.tool to it.arguments },
        )
        assertEquals(listOf(LaunchTarget.Link(page)), phone.screen.launches)
        assertEquals(listOf("OK", "OK", "OK"), calls.map { it.status })
        assertEquals(listOf(false, false, false), calls.map { it.isError })
        assertEquals(listOf("pc-1", "pc-1", "pc-1"), calls.map { it.phoneTask })
        assertTrue(calls.all { it.texts.isNotEmpty() && it.images == 0 }, calls.toString())
        val recorded = phone.events().filterIsInstance<ToolCallRecorded>().map { it.call }
        assertEquals(List(3) { "设备探针：看这一屏" }, recorded.map { it.reason })
        assertEquals(listOf("pc-1"), stopped)
        assertEquals(RunOutcome(RunRecord(4, null, TaskId("pc-1"), null, null), null), outcome)
    }

    @Test
    fun `a task with no page has its first app opened by its package`() {
        val task = appsTask("clock", "browser")
        val (_, calls) = probe(task)
        val clock = TEST_DEVICE.packageOf("clock")
        assertEquals(mapOf("app" to clock), calls.first().arguments)
        assertEquals(LaunchTarget.App(clock, cold = false), phone.screen.launches.single())
    }

    @Test
    fun `a call the phone refuses is kept as it came, and the probe goes on`() {
        phone.screen.unavailable = "the screen is off"
        val (_, calls) = probe(appsTask("clock"))
        assertEquals(3, calls.size)
        assertEquals(listOf(true, true), calls.drop(1).map { it.isError })
        assertTrue(calls.drop(1).all { it.status != "OK" }, calls.toString())
    }

    @Test
    fun `the calls made before an exchange failed are written, and the failure reaches the batch`() {
        val writer = RunWriter.create(runs, "20261123T010203Z-abc124", Redaction(listOf(JvmPhone.TOKEN)))
        val task = appsTask("clock")
        val dir = writer.runDir(task.id, RunMode.A, 1)
        phone.close()
        val runner = ProbeRunner(phone.client(), { error("no stop without a task") }, writer, TEST_DEVICE, WEB_PORT)
        assertThrows<IOException> { runBlocking { runner.run(task, dir) } }
        assertTrue(dir.resolve(PROBE).exists())
        assertEquals(emptyList<ProbeCall>(), calls(dir))
    }

    @Test
    fun `probe json lists the calls as they came`() {
        val call = ProbeCall("phone_observe", mapOf("detail" to "full"), "OK", false, "pc-2", listOf("一屏"), 1)
        assertEquals(listOf(call), probeCalls(probeJson(listOf(call))))
        assertTrue(probeJson(listOf(call)).endsWith("]\n"))
    }

    private companion object {
        const val WEB_PORT = 8080

        fun report(id: TaskId) =
            TaskReport(id, TaskReport.State.STOPPED, null, TaskReport.Stop.USER, null, null, 3, 0, 1, 1, null)
    }
}

/** The calls in [text], as `probe.json` holds them. */
internal fun probeCalls(text: String): List<ProbeCall> =
    Json.decodeFromString(ListSerializer(ProbeCall.serializer()), text)
