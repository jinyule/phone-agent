package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.mcp.JvmPhone
import dev.phoneagent.eval.mcp.McpException
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.Task
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okio.Buffer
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

    private fun writer(runId: String): Pair<RunWriter, Path> {
        val writer = RunWriter.create(runs, runId, Redaction(listOf(JvmPhone.TOKEN)))
        return writer to writer.runDir("t", RunMode.A, 1)
    }

    private fun probe(
        task: Task,
        stop: PhoneTaskStop =
            PhoneTaskStop { id ->
                time += 4.milliseconds
                report(id).also { stopped += id.value }
            },
        runId: String = "20261123T010203Z-abc123",
    ): Pair<RunOutcome, List<ProbeCall>> {
        val (writer, dir) = writer(runId)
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
    fun `a call the phone refuses is kept as it came, the probe goes on, and then fails, the task stopped`() {
        phone.screen.unavailable = "the screen is off"
        val (outcome, calls) = probe(appsTask("clock"))
        assertEquals(3, calls.size)
        assertEquals(listOf(false, true, true), calls.map { it.isError })
        assertTrue(calls.drop(1).all { it.status != "OK" }, calls.toString())
        val refused = calls[1].texts.joinToString(" ")
        assertEquals("t: the probe failed: phone_observe answered an error: $refused", outcome.stop)
        assertEquals(listOf("pc-1"), stopped)
        assertEquals(TaskId("pc-1"), outcome.record.phoneTaskId)
    }

    @Test
    fun `the phone's task is stopped when an exchange fails after it opened`() {
        var observed = 0
        val failing =
            JvmPhone.HTTP
                .newBuilder()
                .addInterceptor { chain ->
                    val body = Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
                    if ("phone_observe" in body && ++observed == 1) throw IOException("the link dropped")
                    chain.proceed(chain.request())
                }.build()
        val (writer, dir) = writer("20261123T010203Z-abc125")
        val client = phone.client(http = failing)
        val stop = PhoneTaskStop { id -> report(id).also { stopped += id.value } }
        val runner = ProbeRunner(client, stop, writer, TEST_DEVICE, WEB_PORT, time)
        val thrown = assertThrows<IOException> { runBlocking { runner.run(appsTask("clock"), dir) } }
        assertEquals("the link dropped", thrown.message)
        assertEquals(listOf("pc-1"), stopped)
        assertEquals(listOf("phone_launch"), calls(dir).map { it.tool })
    }

    @Test
    fun `a stop that fails is logged and stops the batch, after the probe's own failure or alone`() {
        val failing = PhoneTaskStop { throw McpException("the phone did not answer") }
        val left = "the phone's task pc-1 could not be stopped: the phone did not answer"
        val (outcome, _) = probe(appsTask("clock"), failing)
        assertEquals("t: $left", outcome.stop)
        assertEquals("$left\n", runs.resolve("20261123T010203Z-abc123").resolve(HARNESS_LOG).readText())
        phone.screen.unavailable = "the screen is off"
        val (refused, calls) = probe(appsTask("clock"), failing, "20261123T010203Z-abc126")
        val error = calls[1].texts.joinToString(" ")
        val task = checkNotNull(refused.record.phoneTaskId).value
        val leftToo = "the phone's task $task could not be stopped: the phone did not answer"
        assertEquals("t: the probe failed: phone_observe answered an error: $error; $leftToo", refused.stop)
    }

    /** A probe of the clock task, its batch cancelled once it sends `phone_observe`, its task stopped by [stop]. */
    private fun cancelledAtObserve(
        stop: PhoneTaskStop,
        runId: String,
    ): Path {
        val (writer, dir) = writer(runId)
        lateinit var batch: Job
        val cancelling =
            JvmPhone.HTTP
                .newBuilder()
                .addInterceptor { chain ->
                    val body = Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
                    if ("phone_observe" in body) batch.cancel()
                    chain.proceed(chain.request())
                }.build()
        val runner = ProbeRunner(phone.client(http = cancelling), stop, writer, TEST_DEVICE, WEB_PORT, time)
        assertThrows<CancellationException> {
            runBlocking {
                batch = coroutineContext.job
                runner.run(appsTask("clock"), dir)
            }
        }
        return dir
    }

    @Test
    fun `a probe cancelled after the phone opened its task still stops it, and the cancellation goes on`() {
        val stop =
            PhoneTaskStop { id ->
                currentCoroutineContext().ensureActive()
                report(id).also { stopped += id.value }
            }
        val dir = cancelledAtObserve(stop, "20261123T010203Z-abc127")
        assertEquals(listOf("phone_launch"), calls(dir).map { it.tool })
        assertEquals(listOf("pc-1"), stopped)
    }

    @Test
    fun `a cancelled probe whose stop fails logs it, and the cancellation goes on as it was`() {
        val failing = PhoneTaskStop { throw McpException("the phone did not answer") }
        cancelledAtObserve(failing, "20261123T010203Z-abc128")
        val log = runs.resolve("20261123T010203Z-abc128").resolve(HARNESS_LOG).readText()
        assertEquals("the phone's task pc-1 could not be stopped: the phone did not answer\n", log)
    }

    @Test
    fun `a stop that does not end in time is logged and stops the batch`() =
        runTest {
            val (writer, dir) = writer("20261123T010203Z-abc129")
            val runner = ProbeRunner(phone.client(), { awaitCancellation() }, writer, TEST_DEVICE, WEB_PORT, time)
            val outcome = runner.run(appsTask("clock"), dir)
            val left = "the phone's task pc-1 could not be stopped within 30 s"
            assertEquals("t: $left", outcome.stop)
            assertEquals("$left\n", runs.resolve("20261123T010203Z-abc129").resolve(HARNESS_LOG).readText())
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
