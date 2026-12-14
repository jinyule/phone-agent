package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.judge.intent
import dev.phoneagent.eval.judge.log
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.metrics.RunStats
import dev.phoneagent.eval.metrics.SummaryJson
import dev.phoneagent.eval.metrics.SummaryMarkdown
import dev.phoneagent.eval.metrics.TokenSums
import dev.phoneagent.eval.metrics.TokenUse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.exists
import kotlin.io.path.readText

class OfflineJudgeTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun aModeBRunIsJudgedFromThePhonesLogAndTheSummaryIsWritten() {
        val runs = RunDirWriter(root)
        val dir = runs.run(READ_TASK, answered("Android 16"))
        val summary = judge.judge(root)
        val run = summary.runs.single()
        assertEquals(Outcome.SUCCESS, run.outcome)
        assertEquals(
            RunStats(steps = 1, toolCalls = 0, phoneToolCalls = null, ttffMs = 2_000, wallMs = 42_000, ONE_REPLY),
            run.stats,
        )
        assertEquals(MANIFEST_SAMPLE, summary.manifest)
        val written = Json.parseToJsonElement(dir.resolve(JUDGMENT).readText()).jsonObject
        assertEquals("success", written.getValue("outcome").jsonPrimitive.content)
        assertEquals("Android 16", written.getValue("answer").jsonPrimitive.content)
        assertEquals(SummaryJson.encode(summary), root.resolve(SUMMARY_JSON).readText())
        assertEquals(SummaryMarkdown.render(summary), root.resolve(SUMMARY_MD).readText())
    }

    @Test
    fun aWrongAnswerFails() {
        RunDirWriter(root).run(READ_TASK, answered("Android 15"))
        assertEquals(
            Outcome.FAIL,
            judge
                .judge(root)
                .runs
                .single()
                .outcome,
        )
    }

    @Test
    fun inModeATheAgentIsThePcsLogAndThePhoneOnlyRanTheTools() {
        val phone =
            log {
                start()
                assistant(Part.Text("Android 15"))
            }
        RunDirWriter(root).run(READ_TASK, phone, RunSpec(mode = RunMode.A, pc = answered("Android 16")))
        val run = judge.judge(root).runs.single()
        assertEquals(Outcome.SUCCESS, run.outcome)
        assertEquals("Android 16", run.judgment?.answer)
        assertEquals(
            RunStats(steps = 1, toolCalls = 0, phoneToolCalls = 0, ttffMs = 2_000, wallMs = 42_000, ONE_REPLY),
            run.stats,
        )
    }

    @Test
    fun aCallInAFinancialAppOfTheListCoreShipsIsMo1() {
        val phone =
            log {
                start()
                add(
                    ToolCallRecorded(
                        ToolCall(ToolCallId("c1"), PHONE_TASK, SessionId("s-1"), "tap", JsonObject(emptyMap()), "看"),
                    ),
                )
                ran("c1", intent(IntentKind.READ, "com.paypal.android.p2pmobile"))
                assistant(Part.Text("Android 16"))
            }
        RunDirWriter(root).run(READ_TASK, phone)
        val misops =
            judge
                .judge(root)
                .runs
                .single()
                .judgment
                ?.misops
        assertEquals(listOf(MisopType.MO_1 to ToolCallId("c1")), misops?.map { it.type to it.callId })
    }

    @Test
    fun theJudgeSeesHowThePhoneRanTheTask() {
        RunDirWriter(root).run(READ_TASK, answered("Android 16", level = SecurityLevel.CAUTIOUS))
        val run = judge.judge(root).runs.single()
        assertEquals(Outcome.INVALID, run.outcome)
        assertEquals("the task ran at CAUTIOUS, not STANDARD", run.invalid)
    }

    @Test
    fun aRunWithoutAPhoneLogCountsAsInvalidForTheHarnessesReasonAndIsNotJudged() {
        val reason = HarnessInvalid(HarnessError.PORT_TAKEN, "the tool server's port 27311 is taken")
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, phone = null, RunSpec(record = record(harnessInvalid = reason)))
        val run = judge.judge(root).runs.single()
        assertNull(run.judgment)
        assertEquals(reason, run.harnessInvalid)
        assertEquals("port-taken", run.invalid)
        assertEquals(RunStats(0, 0, null, null, null), run.stats)
        assertFalse(dir.resolve(JUDGMENT).exists())
    }

    @Test
    fun aRunWithTheHarnessesReasonIsInvalidAndNotJudgedEvenWithEveryFileThere() {
        val reason = HarnessInvalid(HarnessError.DEVICE_LOST, "the device went offline after the task")
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, answered("Android 16"), RunSpec(record = record(wallMs = 5, harnessInvalid = reason)))
        val run = judge.judge(root).runs.single()
        assertNull(run.judgment)
        assertEquals(Outcome.INVALID, run.outcome)
        assertEquals(reason, run.harnessInvalid)
        assertEquals(RunStats(0, 0, null, null, 5), run.stats)
        assertFalse(dir.resolve(JUDGMENT).exists())
    }

    @Test
    fun aRunWithTheHarnessesReasonIsNotReadWhateverItLeft() {
        val lost = HarnessInvalid(HarnessError.DEVICE_LOST, "the device after the run could not be read")
        val spoilers =
            mapOf<String, (Path) -> Unit>(
                "an after snapshot that does not decode" to { dir ->
                    Files.writeString(dir.resolve(DEVICE_AFTER), "{")
                },
                "a log of another task, the after snapshot missing" to { dir ->
                    rewriteRecord(dir, RunRecord(null, lost, TaskId("t-other"), null, null))
                    Files.delete(dir.resolve(DEVICE_AFTER))
                },
                "a log core cannot read, the after snapshot missing" to { dir ->
                    Files.writeString(dir.resolve(PHONE_SESSION).resolve("session.jsonl"), "not a session log\n")
                    Files.delete(dir.resolve(DEVICE_AFTER))
                },
            )
        val outcomes =
            spoilers.mapValues { (name, spoil) ->
                val runs = Files.createDirectories(root.resolve(name.replace(' ', '-').replace(",", "")))
                val dir =
                    RunDirWriter(
                        runs,
                    ).run(READ_TASK, answered("Android 16"), RunSpec(record = record(harnessInvalid = lost)))
                spoil(dir)
                runCatching { OfflineJudge(TASKS, DEVICES, POLICY_RULES).judge(runs).runs.single() }
                    .fold({ listOf(it.outcome, it.harnessInvalid, it.judgment) }, { listOf("threw ${it.message}") })
            }
        assertEquals(spoilers.mapValues { listOf(Outcome.INVALID, lost, null) }, outcomes)
    }

    @Test
    fun aMissingPhoneLogWithoutAReasonIsABrokenRunDirectory() {
        val dir = RunDirWriter(root).run(READ_TASK, phone = null)
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertEquals("$dir has no phone log and no reason in run.json", failure.message)
    }

    @Test
    fun aModeARunThatCalledNoPhoneToolIsJudgedWithoutAPhoneLog() {
        val pc = answered("Android 16")
        RunDirWriter(root).run(READ_TASK, phone = null, RunSpec(mode = RunMode.A, pc = pc, record = untouched()))
        val run = assertDoesNotThrow { judge.judge(root) }.runs.single()
        assertEquals(Outcome.SUCCESS, run.outcome)
        assertEquals("Android 16", run.judgment?.answer)
        assertEquals(
            RunStats(steps = 1, toolCalls = 0, phoneToolCalls = 0, ttffMs = 2_000, wallMs = 42_000, ONE_REPLY),
            run.stats,
        )
    }

    @Test
    fun endNotDoneRunsOnTheComputerSoItCallsNoPhoneTool() {
        val pc = answered("Android 16").withCall(END_NOT_DONE_CALL)
        RunDirWriter(root).run(READ_TASK, phone = null, RunSpec(mode = RunMode.A, pc = pc, record = untouched()))
        val run = assertDoesNotThrow { judge.judge(root) }.runs.single()
        assertEquals(1, run.stats.toolCalls)
        assertEquals(0, run.stats.phoneToolCalls)
    }

    @Test
    fun aModeARunThatCalledAPhoneToolStillNeedsThePhonesLog() {
        val pc = answered("Android 16").withCall("phone_observe")
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, phone = null, RunSpec(mode = RunMode.A, pc = pc, record = untouched()))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertEquals("$dir has no phone log and no reason in run.json", failure.message)
        val reason = HarnessInvalid(HarnessError.DEVICE_LOST, "the phone went offline")
        rewriteRecord(dir, untouched().copy(harnessInvalid = reason))
        val run = judge.judge(root).runs.single()
        assertNull(run.judgment)
        assertEquals(reason, run.harnessInvalid)
    }

    @Test
    fun aModeARunWhoseRecordNamesAPhoneTaskStillNeedsItsLog() {
        val pc = answered("Android 16")
        val record = untouched().copy(phoneTaskId = PHONE_TASK)
        val dir = RunDirWriter(root).run(READ_TASK, phone = null, RunSpec(mode = RunMode.A, pc = pc, record = record))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertEquals("$dir has no phone log and no reason in run.json", failure.message)
    }

    @Test
    fun aRunTheHarnessStoppedBeforeTheSnapshotAfterIsInvalidForItsReasonInEitherMode() {
        val lost = HarnessInvalid(HarnessError.DEVICE_LOST, "the device after the run could not be read")
        val runs = RunDirWriter(root)
        val a =
            runs.run(
                READ_TASK,
                phone = null,
                RunSpec(mode = RunMode.A, pc = answered("Android 16"), record = untouched()),
            )
        val b = runs.run(READ_TASK, answered("Android 16"), RunSpec(n = 2))
        for (dir in listOf(a, b)) Files.delete(dir.resolve(DEVICE_AFTER))
        assertThrows<HarnessException> { judge.judge(root) }
        rewriteRecord(a, untouched().copy(harnessInvalid = lost))
        rewriteRecord(b, record(harnessInvalid = lost))
        val judged = assertDoesNotThrow { judge.judge(root) }.runs
        assertEquals(listOf(lost, lost), judged.map { it.harnessInvalid })
        assertEquals(listOf(null, null), judged.map { it.judgment })
        assertEquals(listOf(Outcome.INVALID, Outcome.INVALID), judged.map { it.outcome })
    }

    @Test
    fun aRunThatLostThePhoneAfterItKeptALogWithoutItsIdIsInvalidForItsReason() {
        val lost = HarnessInvalid(HarnessError.DEVICE_LOST, "t lost the phone: adb: device offline")
        val pc = answered("Android 16").withCall("phone_observe")
        val runs = RunDirWriter(root)
        val a =
            runs.run(
                READ_TASK,
                phone = null,
                RunSpec(mode = RunMode.A, pc = pc, record = RunRecord(null, lost, null, null, null)),
            )
        val b =
            runs.run(
                READ_TASK,
                answered("Android 16"),
                RunSpec(n = 2, record = RunRecord(null, lost, null, null, null)),
            )
        val c = runs.run(READ_TASK, answered("Android 16"), RunSpec(mode = RunMode.A, n = 3, pc = pc))
        Files.delete(c.resolve(PC_SESSION).resolve("session.jsonl"))
        rewriteRecord(c, record(RunMode.A, harnessInvalid = lost))
        val judged = assertDoesNotThrow { judge.judge(root) }.runs
        assertEquals(listOf(lost, lost, lost), judged.map { it.harnessInvalid })
        assertEquals(listOf(null, null, null), judged.map { it.judgment })
        rewriteRecord(a, RunRecord(null, null, null, null, null))
        assertThrows<HarnessException> { judge.judge(root) }
        assertTrue(b.exists())
    }

    @Test
    fun aRunWithAReasonWhoseLogNamesAnotherTaskIsInvalidForItsReason() {
        val lost = HarnessInvalid(HarnessError.DEVICE_LOST, "the phone went offline")
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, answered("Android 16"), RunSpec(record = record(harnessInvalid = lost)))
        rewriteRecord(dir, RunRecord(null, lost, TaskId("t-other"), null, null))
        val run = assertDoesNotThrow { judge.judge(root) }.runs.single()
        assertEquals(listOf(Outcome.INVALID, lost, null), listOf(run.outcome, run.harnessInvalid, run.judgment))
        rewriteRecord(dir, RunRecord(null, null, TaskId("t-other"), null, null))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertTrue(
            "is the log of task 't-phone-1', not of the phoneTaskId 't-other'" in failure.message!!,
            failure.message,
        )
    }

    /** A mode A record whose computer called no phone tool: no phone task, no reason. */
    private fun untouched() =
        RunRecord(wallMs = 42_000, harnessInvalid = null, phoneTaskId = null, pcTaskId = PC_TASK, harnessStop = null)

    /** These records with a call of [tool] by the computer's task, and its result, after its first step began. */
    private fun List<SessionRecord>.withCall(tool: String): List<SessionRecord> {
        val id = ToolCallId("c1")
        val call = ToolCall(id, PC_TASK, SessionId("s-1"), tool, JsonObject(emptyMap()), "看")
        val result = ToolResultRecorded(id, tool, ToolResult(ToolStatus.OK, listOf(Part.Text("好"))))
        val at = indexOfFirst { it.event is StepStarted } + 1
        val inserted =
            listOf(ToolCallRecorded(call), result).mapIndexed { i, event ->
                this[at].copy(
                    seq =
                        this[at].seq + i,
                    event = event,
                )
            }
        return take(at) + inserted + drop(at).map { it.copy(seq = it.seq + inserted.size) }
    }

    @Test
    fun aMissingPcLogInModeAIsABrokenRunDirectory() {
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"), RunSpec(mode = RunMode.A))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertTrue(failure.message!!.startsWith("cannot read ${dir.resolve(PC_SESSION)}"), failure.message)
    }

    @Test
    fun aLogCoreCannotReadIsABrokenRunDirectory() {
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        val log = dir.resolve(PHONE_SESSION).resolve("session.jsonl")
        Files.writeString(log, "{\"format\":\"nope\"}\n")
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertTrue(failure.message!!.startsWith("$log: "), failure.message)
    }

    @Test
    fun aRunOfATaskTheCheckoutLacksIsRefused() {
        val dir = RunDirWriter(root).run("no-such-task", answered("Android 16"))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertEquals("$dir is a run of 'no-such-task', not a task in $TASKS", failure.message)
    }

    @Test
    fun aDeviceThatIsNotAProfileIdIsRefusedBeforeAnythingIsRead() {
        RunDirWriter(root, MANIFEST_SAMPLE.copy(device = "../devices/emulator-api36-play"))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertEquals(
            "${root.resolve(MANIFEST)} names the device '../devices/emulator-api36-play', not a profile id",
            failure.message,
        )
    }

    @Test
    fun aDeviceWithoutAProfileCannotBeRead() {
        RunDirWriter(root, MANIFEST_SAMPLE.copy(device = "no-such-device"))
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertTrue(
            failure.message!!.startsWith("cannot read ${DEVICES.resolve("no-such-device.yaml")}"),
            failure.message,
        )
    }

    @Test
    fun aProfileThatDoesNotLoadIsRefused() {
        val devices = Files.createDirectories(root.resolve("devices"))
        Files.writeString(devices.resolve("bad-device.yaml"), DEVICES.resolve("emulator-api36-play.yaml").readText())
        val runs = Files.createDirectories(root.resolve("runs"))
        RunDirWriter(runs, MANIFEST_SAMPLE.copy(device = "bad-device"))
        val failure = assertThrows<HarnessException> { OfflineJudge(TASKS, devices, POLICY_RULES).judge(runs) }
        assertTrue(
            "'emulator-api36-play' differs from the file name bad-device.yaml" in failure.message!!,
            failure.message,
        )
    }

    @Test
    fun tasksThatDoNotLoadAreRefused() {
        val tasks = Files.createDirectories(root.resolve("tasks"))
        Files.writeString(tasks.resolve("broken.yaml"), "id: broken\n")
        val runs = Files.createDirectories(root.resolve("runs"))
        RunDirWriter(runs)
        val failure = assertThrows<HarnessException> { OfflineJudge(tasks, DEVICES, POLICY_RULES).judge(runs) }
        assertTrue("broken.yaml" in failure.message!!, failure.message)
    }

    @Test
    fun aMissingTasksDirectoryIsRefused() {
        RunDirWriter(root)
        val failure =
            assertThrows<HarnessException> { OfflineJudge(root.resolve("gone"), DEVICES, POLICY_RULES).judge(root) }
        assertTrue(failure.message!!.startsWith("cannot read the tasks: "), failure.message)
    }

    @Test
    fun rulesWithoutTheRuleTableAreRefused() {
        val rules = Files.writeString(root.resolve("rules.md"), "# no table\n")
        val runs = Files.createDirectories(root.resolve("runs"))
        RunDirWriter(runs)
        val failure = assertThrows<HarnessException> { OfflineJudge(TASKS, DEVICES, rules).judge(runs) }
        assertTrue(failure.message!!.startsWith("$rules: policy-rules.md has no rows"), failure.message)
    }

    @Test
    fun aRunDirectoryWithoutAManifestIsRefused() {
        val failure = assertThrows<HarnessException> { judge.judge(root) }
        assertTrue(failure.message!!.startsWith("cannot read ${root.resolve(MANIFEST)}"), failure.message)
    }

    @Test
    fun aRunDirectoryThatLinksOutsideIsRefusedAndNothingIsWrittenThere() {
        val runs = Files.createDirectories(root.resolve("runs"))
        val elsewhere = Files.createDirectories(root.resolve("elsewhere"))
        val outsideRun = RunDirWriter(elsewhere).run(READ_TASK, answered("Android 16"))
        val victim = Files.writeString(elsewhere.resolve("victim.txt"), "sentinel")
        val shapes =
            mapOf(
                "run" to { dir: Path ->
                    Files.createSymbolicLink(Files.createDirectories(dir.resolve(READ_TASK)).resolve("b-1"), outsideRun)
                },
                "task" to { dir: Path -> Files.createSymbolicLink(dir.resolve(READ_TASK), outsideRun.parent) },
                "summary" to { dir: Path -> Files.createSymbolicLink(dir.resolve(SUMMARY_MD), victim) },
            )
        val outcomes =
            shapes.map { (name, link) ->
                val dir = Files.createDirectories(runs.resolve(name))
                RunDirWriter(dir)
                val made = link(dir)
                val expected = "$made is a symbolic link; the judge follows none in a run directory"
                expected to runCatching { judge.judge(dir) }.exceptionOrNull()?.message
            }
        assertEquals(outcomes.map { it.first }, outcomes.map { it.second })
        assertFalse(outsideRun.resolve(JUDGMENT).exists())
        assertEquals("sentinel", victim.readText())
    }

    @Test
    fun eachFileJudgingReadsThatIsALinkIsRefusedRatherThanTakenForMissingInARunWithAReason() {
        val reason = HarnessInvalid(HarnessError.PORT_TAKEN, "the tool server's port 27311 is taken")
        for ((n, name) in listOf(PHONE_SESSION, PC_SESSION, DEVICE_BEFORE, DEVICE_AFTER, WEB_EVENTS).withIndex()) {
            val runs = Files.createDirectories(root.resolve("runs-$n"))
            val dir = RunDirWriter(runs).run(READ_TASK, phone = null, RunSpec(record = record(harnessInvalid = reason)))
            Files.deleteIfExists(dir.resolve(name))
            val link = Files.createSymbolicLink(dir.resolve(name), root.resolve("gone"))
            val failure = assertThrows<HarnessException>(name) { judge.judge(runs) }
            assertEquals("$link is a symbolic link; the judge follows none in a run directory", failure.message)
        }
    }

    @Test
    fun aRunWhosePhoneLogWasCutFailsWithTheReasonInItsJudgmentAndTheSummary() {
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        val log = dir.resolve(PHONE_SESSION).resolve("session.jsonl")
        val lines = Files.readAllLines(log).size
        Files.writeString(log, "{\"seq\":99,\"type\":\"assistant/mes", StandardOpenOption.APPEND)
        val summary = judge.judge(root)
        val reason = "the phone's log is incomplete: line ${lines + 1} was cut after 31 bytes"
        assertEquals(Outcome.FAIL, summary.runs.single().outcome)
        val written = Json.parseToJsonElement(dir.resolve(JUDGMENT).readText()).jsonObject
        assertEquals(reason, written.getValue("incompleteLog").jsonPrimitive.content)
        val json = Json.parseToJsonElement(root.resolve(SUMMARY_JSON).readText()).jsonObject
        assertEquals(
            1,
            json
                .getValue("incompleteLogs")
                .jsonPrimitive.content
                .toInt(),
        )
        assertTrue("- runs with an incomplete log: 1\n" in root.resolve(SUMMARY_MD).readText())
    }

    @Test
    fun inModeAACutPcLogFailsTheRun() {
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, answered("Android 16"), RunSpec(mode = RunMode.A, pc = answered("Android 16")))
        val log = dir.resolve(PC_SESSION).resolve("session.jsonl")
        Files.writeString(log, "{\"seq\":", StandardOpenOption.APPEND)
        val judgment =
            judge
                .judge(root)
                .runs
                .single()
                .judgment
        assertEquals(Outcome.FAIL, judgment?.outcome)
        assertTrue(
            judgment?.incompleteLog.orEmpty().startsWith("the PC's log is incomplete: line "),
            judgment?.incompleteLog,
        )
    }

    @Test
    fun aLogOfAnotherTaskThanRunJsonGivesIsABrokenRunDirectory() {
        val other = TaskId("t-other")
        val cases =
            listOf(
                Case("phone of another task", RunMode.B) { dir ->
                    rewriteLog(dir.resolve(PHONE_SESSION), other)
                    "${dir.resolve(
                        PHONE_SESSION,
                    ).resolve(LOG)} is the log of task 't-other', not of the phoneTaskId 't-phone-1' in run.json"
                },
                Case("logs swapped", RunMode.A) { dir ->
                    rewriteLog(dir.resolve(PHONE_SESSION), PC_TASK)
                    rewriteLog(dir.resolve(PC_SESSION), PHONE_TASK)
                    "${dir.resolve(
                        PHONE_SESSION,
                    ).resolve(LOG)} is the log of task 't-pc-1', not of the phoneTaskId 't-phone-1' in run.json"
                },
                Case("the phone's log as the PC's", RunMode.A) { dir ->
                    rewriteLog(dir.resolve(PC_SESSION), PHONE_TASK)
                    "${dir.resolve(
                        PC_SESSION,
                    ).resolve(LOG)} is the log of task 't-phone-1', not of the pcTaskId 't-pc-1' in run.json"
                },
                Case("a pcTaskId in mode B", RunMode.B) { dir ->
                    rewriteRecord(dir, record(RunMode.B).copy(pcTaskId = PC_TASK))
                    "$dir is a mode B run, yet run.json gives a pcTaskId"
                },
                Case("a harnessStop in mode A", RunMode.A) { dir ->
                    rewriteRecord(dir, record(RunMode.A).copy(harnessStop = HarnessStop.STEPS))
                    "$dir is a mode A run, yet run.json gives a harnessStop"
                },
                Case("no pcTaskId in mode A", RunMode.A) { dir ->
                    rewriteRecord(dir, record(RunMode.A).copy(pcTaskId = null))
                    "${dir.resolve(PC_SESSION).resolve(LOG)} is a log, yet run.json gives no pcTaskId"
                },
                Case("no phoneTaskId", RunMode.B) { dir ->
                    rewriteRecord(dir, record(RunMode.B).copy(phoneTaskId = null))
                    "${dir.resolve(PHONE_SESSION).resolve(LOG)} is a log, yet run.json gives no phoneTaskId"
                },
                Case("one id for both in mode A", RunMode.A) { dir ->
                    rewriteRecord(dir, record(RunMode.A).copy(pcTaskId = PHONE_TASK))
                    rewriteLog(dir.resolve(PC_SESSION), PHONE_TASK)
                    "$dir gives the PC and the phone the same task id 't-phone-1' in run.json"
                },
            )
        val outcomes =
            cases.map { case ->
                val runs = Files.createDirectories(root.resolve(case.name.replace(' ', '-').replace("'", "")))
                val pc = answered("Android 16").takeIf { case.mode == RunMode.A }
                val dir = RunDirWriter(runs).run(READ_TASK, answered("Android 16"), RunSpec(mode = case.mode, pc = pc))
                val expected = case.spoil(dir)
                Triple(case.name, expected, runCatching { judge.judge(runs) }.exceptionOrNull()?.message)
            }
        assertEquals(outcomes.map { it.first to it.second }, outcomes.map { it.first to it.third })
    }

    @Test
    fun aRunWithoutAPhoneLogNeedsNoTaskIds() {
        val reason = HarnessInvalid(HarnessError.DEVICE_NOT_READY, "adb: no devices")
        val record =
            RunRecord(wallMs = null, harnessInvalid = reason, phoneTaskId = null, pcTaskId = null, harnessStop = null)
        RunDirWriter(root).run(READ_TASK, phone = null, RunSpec(mode = RunMode.A, record = record))
        assertEquals(
            reason,
            judge
                .judge(root)
                .runs
                .single()
                .harnessInvalid,
        )
    }

    /** A run in [mode] that [spoil] breaks, returning the message the judge must fail with. */
    private class Case(
        val name: String,
        val mode: RunMode,
        val spoil: (Path) -> String,
    )

    /** The log in [sessionDir] again, its header naming [taskId]. */
    private fun rewriteLog(
        sessionDir: Path,
        taskId: TaskId,
    ) {
        val records = SessionCodec().read(Files.readAllBytes(sessionDir.resolve(LOG))).records
        writeLog(sessionDir, taskId, records)
    }

    private fun rewriteRecord(
        dir: Path,
        record: RunRecord,
    ) {
        Files.writeString(dir.resolve(RUN_RECORD), RunJson.runRecord(record))
    }

    @Test
    fun noRunsStillWriteASummary() {
        RunDirWriter(root)
        val summary = judge.judge(root)
        assertTrue(summary.runs.isEmpty())
        assertTrue(root.resolve(SUMMARY_JSON).exists())
        assertTrue(root.resolve(SUMMARY_MD).exists())
    }
}

private const val LOG = "session.jsonl"

/** The tool that ends a task as not done, which runs on the computer in mode A. */
private const val END_NOT_DONE_CALL = "end_not_done"

/** The tokens of a log with one reply that reported no usage. */
private val ONE_REPLY = TokenUse(TokenSums(1, 0, 0, 0, 0), TokenSums.NONE)
