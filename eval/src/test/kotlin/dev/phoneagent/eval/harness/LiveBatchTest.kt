package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.DumpsysAccessibility
import dev.phoneagent.eval.device.DumpsysWindowFocus
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.RAW_QUERY
import dev.phoneagent.eval.device.SettingsGet
import dev.phoneagent.eval.device.TaskDevice
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.mcp.McpException
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** A batch's runs: each set up on a checked device, recorded, reset and checked; a stop ends the batch. */
class LiveBatchTest {
    @TempDir
    lateinit var runs: Path

    private val adb = FakeAdb()
    private val web = FakeWebServer.start(0) { 1L }
    private val ran = mutableListOf<String>()

    @AfterEach
    fun close() = web.close()

    private fun batch(
        baseline: Map<SettingKey, String?> = BASELINE,
        budget: RequestBudget = RequestBudget(LIMIT),
    ): Pair<LiveBatch, RunWriter> {
        val writer = RunWriter.create(runs, RUN_ID, Redaction(listOf(Secret("never-written"))))
        val device = BatchDevice(adb, TEST_DEVICE) {}
        val taskDevice = { task: Task -> TaskDevice(adb, task, TEST_DEVICE, { Path.of("/nowhere", it) }) }
        return LiveBatch(device, taskDevice, writer, web, budget, baseline) to writer
    }

    /** Scripts a device as the preparation left it: [service] its accessibility dump. */
    private fun ready(service: String = BOUND) {
        adb.answer(line(DumpsysAccessibility), service)
        for (key in ANIMATIONS) adb.answer(line(SettingsGet(key)), "0\n")
        adb.answer(line(DumpsysWindowFocus), "  mCurrentFocus=Window{1 u0 ${TEST_DEVICE.launcher}/.Launcher}\n")
        adb.answer(RAW_QUERY, "No result found.\n")
    }

    private fun runner(stopAt: String? = null): ModeRunner =
        ModeRunner { task, dir ->
            ran += "${task.id}@${dir.fileName}"
            RunOutcome(record(RunMode.B, wallMs = 5), "limit".takeIf { task.id == stopAt })
        }

    @Test
    fun `each run is set up on a checked device, snapshotted, reset, checked and recorded`() {
        ready()
        val (batch, writer) = batch()
        val planned =
            listOf(
                PlannedRun(task("first"), RunMode.B, 1),
                PlannedRun(task("first"), RunMode.B, 2),
                PlannedRun(task("second"), RunMode.B, 1),
            )
        val end = runBlocking { batch.run(planned, mapOf(RunMode.B to runner())) }
        assertEquals(BatchEnd(planned, emptyList(), null), end)
        assertEquals(listOf("first@b-1", "first@b-2", "second@b-1"), ran)
        for (dir in listOf("first/b-1", "first/b-2", "second/b-1").map(writer.root::resolve)) {
            for (file in listOf(RUN_RECORD, DEVICE_BEFORE, DEVICE_AFTER, WEB_EVENTS)) {
                assertTrue(dir.resolve(file).exists(), "$dir/$file")
            }
            assertEquals(record(RunMode.B, wallMs = 5), RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText()))
        }
    }

    @Test
    fun `a run's posts are its own, the server starting each run with none`() {
        ready()
        val (batch, writer) = batch()
        val posting =
            ModeRunner { _, _ ->
                post("/post", "text=hi")
                RunOutcome(record(RunMode.B, wallMs = 5), null)
            }
        runBlocking { batch.run(TWO, mapOf(RunMode.B to posting)) }
        for (dir in listOf("a/b-1", "b/b-1").map(writer.root::resolve)) {
            assertEquals(1, EvidenceJson.webEventsOf(dir, dir.resolve(WEB_EVENTS).readText()).size, dir.toString())
        }
    }

    @Test
    fun `a runner's stop ends the batch, and the runs after it are not run`() {
        ready()
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner(stopAt = "a"))) }
        assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), "limit"), end)
        assertFalse(writer.root.resolve("b").exists())
    }

    @Test
    fun `a device not ready leaves the run not set up, and stops the batch`() {
        ready(service = UNBOUND)
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner())) }
        assertEquals("a could not be set up: this app's accessibility service is not bound", end.stop)
        assertEquals(emptyList<String>(), ran)
        val dir = writer.root.resolve("a/b-1")
        val record = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText())
        assertEquals(HarnessError.SETUP_FAILED, record.harnessInvalid?.code)
        assertNull(record.phoneTaskId)
        assertFalse(dir.resolve(DEVICE_BEFORE).exists())
    }

    @Test
    fun `a reset that leaves a setting makes the run not count and stops the batch`() {
        ready()
        val (batch, writer) = batch(BASELINE + (FONT to "1.0"))
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner())) }
        assertEquals("after a, the reset left: $FONT is , not 1.0", end.stop)
        assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), end.stop), end)
        val dir = writer.root.resolve("a/b-1")
        val record = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText())
        assertEquals(HarnessError.RESET_FAILED, record.harnessInvalid?.code)
        assertEquals(listOf("a@b-1"), ran)
    }

    @Test
    fun `a device that cannot be read after the run makes it not count and stops the batch`() {
        ready()
        adb.answer(RAW_QUERY, out("", exit = 1, stderr = "error: device offline"))
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner())) }
        val dir = writer.root.resolve("a/b-1")
        val record = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText())
        assertEquals(HarnessError.DEVICE_LOST, record.harnessInvalid?.code)
        assertEquals("after a, ${record.harnessInvalid?.detail}", end.stop)
        assertTrue(end.stop.orEmpty().contains("the device after the run could not be read"), end.stop)
        assertFalse(dir.resolve(DEVICE_AFTER).exists())
        assertTrue(dir.resolve(WEB_EVENTS).exists())
        assertEquals(listOf("a@b-1"), ran)
    }

    @Test
    fun `a runner that loses the phone makes the run not count and stops the batch`() {
        val failures =
            listOf(
                McpException("the phone's tool server closed the stream"),
                AdbException("adb: device offline"),
                DeviceStateException("the launcher does not have the focus"),
            )
        for (failure in failures) {
            ready()
            val (batch, writer) = batch()
            val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to ModeRunner { _, _ -> throw failure })) }
            assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), "a lost the phone: ${failure.message}"), end)
            val dir = writer.root.resolve("a/b-1")
            val record = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText())
            assertEquals(HarnessInvalid(HarnessError.DEVICE_LOST, end.stop.orEmpty()), record.harnessInvalid)
            writer.root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `once the budget is spent the runs left are not run`() {
        ready()
        val budget = RequestBudget(2)
        val (batch, writer) = batch(budget = budget)
        val spending =
            ModeRunner { task, _ ->
                ran += task.id
                budget.spend(2)
                RunOutcome(record(RunMode.B, wallMs = 5), null)
            }
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to spending)) }
        assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), "the batch's request budget (2) is spent"), end)
        assertEquals(listOf("a"), ran)
        assertFalse(writer.root.resolve("b").exists())
    }

    private fun post(
        path: String,
        body: String,
    ) {
        val uri = URI("http://127.0.0.1:${web.address.port}$path")
        val request =
            HttpRequest
                .newBuilder(uri)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding())
    }

    private companion object {
        const val RUN_ID = "20261122T010203Z-a1b2c3"
        const val LIMIT = 10
        val FONT = SettingKey(Namespace.SYSTEM, "font_scale")
        val BASELINE: Map<SettingKey, String?> = TRACKED_SETTINGS.associateWith { "" }
        val ANIMATIONS =
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
                .map { SettingKey(Namespace.GLOBAL, it) }
        const val BOUND = "     Bound services:{Service[label=PhoneAgent screen control]}\n     Crashed services:{}\n"
        const val UNBOUND = "     Bound services:{}\n     Crashed services:{}\n"

        fun task(id: String): Task = appsTask("browser").copy(id = id)

        val TWO = listOf(PlannedRun(task("a"), RunMode.B, 1), PlannedRun(task("b"), RunMode.B, 1))
    }
}
