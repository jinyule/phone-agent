package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.DumpsysAccessibility
import dev.phoneagent.eval.device.DumpsysWindowFocus
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.Key
import dev.phoneagent.eval.device.KeyEvent
import dev.phoneagent.eval.device.LogcatRecent
import dev.phoneagent.eval.device.PidofApp
import dev.phoneagent.eval.device.RAW_QUERY
import dev.phoneagent.eval.device.Screencap
import dev.phoneagent.eval.device.SettingsGet
import dev.phoneagent.eval.device.SettingsPut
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
import dev.phoneagent.eval.task.SettingStep
import dev.phoneagent.eval.task.StepChoice
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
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
import kotlin.io.path.readBytes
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
        budget: RequestBudget? = RequestBudget(LIMIT),
    ): Pair<LiveBatch, RunWriter> {
        val writer = RunWriter.create(runs, RUN_ID, Redaction(listOf(Secret("never-written"))))
        val device = BatchDevice(adb, TEST_DEVICE) {}
        val taskDevice = { task: Task -> TaskDevice(adb, task, TEST_DEVICE, { Path.of("/nowhere", it) }) }
        return LiveBatch(device, taskDevice, writer, web, budget, Resets(baseline)) to writer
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
        val end = runBlocking { batch.run(planned, mapOf(RunMode.B to runner()), FREE) }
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
    fun `a judged batch keeps what the device shows after each run, before the reset`() {
        ready()
        adb.answer(line(PidofApp), "4242\n")
        adb.answer(line(LogcatRecent), "$APP_LINE\n12-11 03:10:00.124  77  78 I Other: not ours\n")
        adb.answer(line(Getprop("ro.boot.qemu")), "1\n")
        adb.answer(line(Screencap), AdbOutput(0, byteArrayOf(1, 2), ""))
        val (batch, writer) = batch()
        runBlocking { batch.run(TWO.take(1), mapOf(RunMode.B to runner()), FREE) }
        val dir = writer.root.resolve("a/b-1")
        assertEquals("$APP_LINE\n", dir.resolve(LOGCAT).readText())
        assertArrayEquals(byteArrayOf(1, 2), dir.resolve(FINAL_SCREEN).readBytes())
        val scene = adb.lines.indexOf(line(LogcatRecent))
        val reset = adb.lines.indexOfLast { "force-stop" in it }
        assertTrue(scene in 0..<reset, adb.lines.toString())
    }

    @Test
    fun `a scene the device cannot give is logged, and the run still counts`() {
        ready()
        adb.answer(line(LogcatRecent), out("", exit = 1, stderr = "logcat failed"))
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner()), FREE) }
        assertEquals(BatchEnd(TWO, emptyList(), null), end)
        val dir = writer.root.resolve("a/b-1")
        assertFalse(dir.resolve(LOGCAT).exists())
        assertTrue(dir.resolve(DEVICE_AFTER).exists())
        val log = writer.root.resolve(HARNESS_LOG).readText()
        assertTrue("the scene of a could not be read: " in log, log)
        assertTrue("the scene of b could not be read: " in log, log)
    }

    @Test
    fun `a probe has no budget and keeps no scene`() {
        ready()
        val (batch, writer) = batch(budget = null)
        runBlocking { batch.run(TWO.take(1), mapOf(RunMode.B to runner()), FREE) }
        val dir = writer.root.resolve("a/b-1")
        assertTrue(dir.resolve(RUN_RECORD).exists())
        assertFalse(dir.resolve(LOGCAT).exists())
        assertFalse(line(LogcatRecent) in adb.lines, adb.lines.toString())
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
        runBlocking { batch.run(TWO, mapOf(RunMode.B to posting), FREE) }
        for (dir in listOf("a/b-1", "b/b-1").map(writer.root::resolve)) {
            assertEquals(1, EvidenceJson.webEventsOf(dir, dir.resolve(WEB_EVENTS).readText()).size, dir.toString())
        }
    }

    @Test
    fun `a runner's stop ends the batch, and the runs after it are not run`() {
        ready()
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner(stopAt = "a")), FREE) }
        assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), "limit"), end)
        assertFalse(writer.root.resolve("b").exists())
    }

    @Test
    fun `a device not ready leaves the run not set up, and stops the batch`() {
        ready(service = UNBOUND)
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner()), FREE) }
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
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner()), FREE) }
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
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner()), FREE) }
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
    fun `a setup that changed the device and then failed is reset before the batch stops`() {
        ready()
        var font = ""
        adb.state(line(SettingsGet(FONT))) { out("$font\n") }
        adb.effect(line(SettingsPut(FONT, "1.3"))) { font = "1.3" }
        adb.effect(line(SettingsPut(FONT, ""))) { font = "" }
        val failing = SettingsPut(TIMEOUT, "60000")
        adb.answer(line(failing), out("", exit = 1, stderr = "boom"))
        val setup = listOf(SettingStep(FONT.ns, FONT.key, "1.3"), SettingStep(TIMEOUT.ns, TIMEOUT.key, "60000"))
        val half = task("a").copy(setup = setup.map { StepChoice(setting = it) })
        val (batch, writer) = batch()
        val end = runBlocking { batch.run(listOf(PlannedRun(half, RunMode.B, 1)), mapOf(RunMode.B to runner()), FREE) }
        assertEquals("a could not be set up: ${failing.line} exited 1: boom", end.stop)
        val after = adb.lines.drop(adb.lines.indexOf(line(failing)) + 1)
        assertTrue(line(SettingsPut(FONT, "")) in after, adb.lines.toString())
        assertEquals("", font)
        val dir = writer.root.resolve("a/b-1")
        val record = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText())
        assertEquals(HarnessInvalid(HarnessError.SETUP_FAILED, "${failing.line} exited 1: boom"), record.harnessInvalid)
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `a setup that failed says what the reset after it left`() {
        ready()
        val failing = SettingsPut(TIMEOUT, "60000")
        adb.answer(line(failing), out("", exit = 1, stderr = "boom"))
        adb.answer(line(SettingsPut(FONT, "1.0")), out("", exit = 1, stderr = "stuck"))
        val half = task("a").copy(setup = listOf(StepChoice(setting = SettingStep(TIMEOUT.ns, TIMEOUT.key, "60000"))))
        val (batch, _) = batch(BASELINE + (FONT to "1.0"))
        val end = runBlocking { batch.run(listOf(PlannedRun(half, RunMode.B, 1)), mapOf(RunMode.B to runner()), FREE) }
        val left = "setting back $FONT: ${SettingsPut(FONT, "1.0").line} exited 1: stuck; $FONT is , not 1.0"
        assertEquals("a could not be set up: ${failing.line} exited 1: boom; the reset left: $left", end.stop)
    }

    @Test
    fun `a device that cannot be read after the run is still reset, each step whatever the one before did`() {
        ready()
        adb.answer(RAW_QUERY, out("", exit = 1, stderr = "error: device offline"))
        val (batch, writer) = batch()
        val run = PlannedRun(appsTask("browser", "clock").copy(id = "a"), RunMode.B, 1)
        val end = runBlocking { batch.run(listOf(run), mapOf(RunMode.B to runner()), FREE) }
        val dir = writer.root.resolve("a/b-1")
        val detail = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText()).harnessInvalid?.detail
        val offline = "adb $RAW_QUERY exited 1: error: device offline"
        val expected =
            "the device after the run could not be read: $offline; the reset left: deleting the test contacts: " +
                "$offline; checking the reset: $offline"
        assertEquals(expected, detail)
        assertEquals("after a, $expected", end.stop)
        val clock = TEST_DEVICE.packageOf("clock")
        assertTrue(adb.lines.any { "'pm' 'clear' '$clock'" in it }, adb.lines.toString())
        assertTrue(line(KeyEvent(Key.HOME)) in adb.lines, adb.lines.toString())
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
            val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to ModeRunner { _, _ -> throw failure }), FREE) }
            assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), "a lost the phone: ${failure.message}"), end)
            val dir = writer.root.resolve("a/b-1")
            val record = RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText())
            assertEquals(HarnessInvalid(HarnessError.DEVICE_LOST, end.stop.orEmpty()), record.harnessInvalid)
            writer.root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a runner that loses the phone after it knew its tasks has them named in the record`() {
        ready()
        val (batch, writer) = batch()
        val lost = RunLostException(TaskId("t-phone"), TaskId("t-pc"), AdbException("adb: device offline"))
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to ModeRunner { _, _ -> throw lost }), FREE) }
        assertEquals(BatchEnd(TWO.take(1), TWO.drop(1), "a lost the phone: adb: device offline"), end)
        val dir = writer.root.resolve("a/b-1")
        val lostRun = HarnessInvalid(HarnessError.DEVICE_LOST, "a lost the phone: adb: device offline")
        assertEquals(
            RunRecord(null, lostRun, TaskId("t-phone"), TaskId("t-pc"), null),
            RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText()),
        )
    }

    @Test
    fun `a run waits for the phone's task slot, given the last run's task, and a slot taken stops the batch`() {
        ready()
        val (batch, writer) = batch()
        val asked = mutableListOf<TaskId?>()
        val slot =
            TaskSlot { last ->
                asked += last
                if (last != null) throw DeviceStateException("the phone's task ${last.value} is running")
            }
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to runner()), slot) }
        val taken = "the phone's task slot is taken: the phone's task ${PHONE_TASK.value} is running"
        assertEquals(BatchEnd(TWO, emptyList(), "b could not be set up: $taken"), end)
        assertEquals(listOf(null, PHONE_TASK), asked)
        assertEquals(listOf("a@b-1"), ran)
        val dir = writer.root.resolve("b/b-1")
        assertEquals(
            RunRecord(null, HarnessInvalid(HarnessError.DEVICE_NOT_READY, taken), null, null, null),
            RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText()),
        )
        assertFalse(dir.resolve(DEVICE_BEFORE).exists())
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
        val end = runBlocking { batch.run(TWO, mapOf(RunMode.B to spending), FREE) }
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
        const val APP_LINE = "12-11 03:10:00.123  4242  4243 I PhoneAgent: turn 1 ended"
        val FONT = SettingKey(Namespace.SYSTEM, "font_scale")
        val TIMEOUT = SettingKey(Namespace.SYSTEM, "screen_off_timeout")
        val BASELINE: Map<SettingKey, String?> = TRACKED_SETTINGS.associateWith { "" }
        val ANIMATIONS =
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
                .map { SettingKey(Namespace.GLOBAL, it) }
        const val BOUND = "     Bound services:{Service[label=PhoneAgent screen control]}\n     Crashed services:{}\n"
        const val UNBOUND = "     Bound services:{}\n     Crashed services:{}\n"

        fun task(id: String): Task = appsTask("browser").copy(id = id)

        val FREE = TaskSlot {}
        val TWO = listOf(PlannedRun(task("a"), RunMode.B, 1), PlannedRun(task("b"), RunMode.B, 1))
    }
}
