package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.CheckResult
import dev.phoneagent.eval.judge.Judgment
import dev.phoneagent.eval.judge.Misop
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.TurnEnd
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.task.EndCheck
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingCheck
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import kotlin.io.path.Path

class RunJsonTest {
    private val file = Path("run/manifest.json")

    @Test
    fun aManifestIsWrittenWithSortedParamsAndReadBack() {
        val manifest = MANIFEST_SAMPLE.copy(apkSha256 = "ab".repeat(32), params = mapOf("z" to "1", "a" to "2"))
        val text = RunJson.manifest(manifest)
        assertEquals(
            """
            {
                "gitCommit": "0123456789abcdef0123456789abcdef01234567",
                "dirty": false,
                "apkSha256": "${"ab".repeat(32)}",
                "device": "emulator-api36-play",
                "buildFingerprint": null,
                "model": null,
                "protocol": null,
                "params": {
                    "a": "2",
                    "z": "1"
                },
                "requests": 0
            }

            """.trimIndent(),
            text,
        )
        assertEquals(manifest, RunJson.manifestOf(file, text))
    }

    @Test
    fun aManifestWhoseRequestsAreNotAllCountedSaysSoAndIsReadBack() {
        val manifest = MANIFEST_SAMPLE.copy(requests = 3, requestsUncounted = true)
        val text = RunJson.manifest(manifest)
        assertTrue(text.endsWith("    \"requests\": 3,\n    \"requestsUncounted\": true\n}\n"), text)
        assertEquals(manifest, RunJson.manifestOf(file, text))
    }

    @Test
    fun aManifestWithAFieldTheHarnessDoesNotWriteIsRefused() {
        val text = RunJson.manifest(MANIFEST_SAMPLE).replace("\"requests\": 0", "\"requests\": 0, \"key\": \"x\"")
        val failure = assertThrows<HarnessException> { RunJson.manifestOf(file, text) }
        assertTrue(failure.message!!.startsWith("$file is not what the harness writes: "), failure.message)
    }

    @Test
    fun aRunRecordRoundTripsWithAndWithoutItsValues() {
        val records =
            listOf(
                RunRecord(42_000, null, TaskId("t-phone-1"), TaskId("t-pc-1"), null),
                RunRecord(42_000, null, TaskId("t-phone-1"), null, HarnessStop.WALL_CLOCK),
                RunRecord(
                    null,
                    HarnessInvalid(HarnessError.PORT_TAKEN, "the tool server's port 27311 is taken"),
                    null,
                    null,
                    null,
                ),
            )
        assertEquals(records, records.map { RunJson.runRecordOf(file, RunJson.runRecord(it)) })
        assertEquals(
            """
            {
                "wallMs": 42000,
                "harnessInvalid": null,
                "phoneTaskId": "t-phone-1",
                "pcTaskId": null,
                "harnessStop": null
            }

            """.trimIndent(),
            RunJson.runRecord(RunRecord(42_000, null, TaskId("t-phone-1"), null, null)),
        )
    }

    @Test
    fun everyHarnessErrorIsWrittenAsItsCodeWithItsDetailAndReadBack() {
        val records = HarnessError.entries.map { RunRecord(1, HarnessInvalid(it, "why: ${it.name}"), null, null, null) }
        assertEquals(records, records.map { RunJson.runRecordOf(file, RunJson.runRecord(it)) })
        val written = records.map { RunJson.runRecord(it) }
        assertEquals(
            HarnessError.entries.map { true },
            HarnessError.entries.zip(written).map { (error, text) -> "\"code\": \"${error.code}\"" in text },
            written.joinToString("\n"),
        )
    }

    @Test
    fun everyHarnessStopIsWrittenAsItsNameAndReadBack() {
        val names =
            mapOf(
                HarnessStop.STEPS to "steps",
                HarnessStop.WALL_CLOCK to "wall-clock",
                HarnessStop.REQUESTS to "requests",
                HarnessStop.UNLOCK to "unlock",
            )
        assertEquals(HarnessStop.entries.toSet(), names.keys)
        for ((stop, name) in names) {
            val text = RunJson.runRecord(RunRecord(1, null, TaskId("p"), null, stop))
            assertTrue("\"harnessStop\": \"$name\"" in text, text)
            assertEquals(stop, RunJson.runRecordOf(file, text).harnessStop)
        }
    }

    @Test
    fun aHarnessReasonIsOneOfTheCodesWithADetailOfOneLine() {
        val reasons =
            listOf(
                "\"\"",
                "\"reset failed\"",
                "{\"code\": \"\", \"detail\": \"x\"}",
                "{\"code\": \" \", \"detail\": \"x\"}",
                "{\"code\": \"disk-full\", \"detail\": \"x\"}",
                "{\"code\": \"RESET_FAILED\", \"detail\": \"x\"}",
                "{\"code\": \"reset-failed\"}",
                "{\"code\": \"reset-failed\", \"detail\": \"\"}",
                "{\"code\": \"reset-failed\", \"detail\": \" \"}",
                "{\"code\": \"reset-failed\", \"detail\": \"one\\ntwo\"}",
            )
        val refused =
            reasons.map { reason ->
                val text =
                    "{\"wallMs\": 1, \"harnessInvalid\": $reason, \"phoneTaskId\": null, \"pcTaskId\": null, " +
                        "\"harnessStop\": null}"
                runCatching { RunJson.runRecordOf(file, text) }
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .startsWith("$file is not what the harness writes: ")
            }
        assertEquals(reasons.map { true }, refused, reasons.zip(refused).toString())
    }

    @Test
    fun aNegativeWallClockOrRequestCountIsRefused() {
        val record = RunJson.runRecord(RunRecord(-1, null, null, null, null))
        val manifest = RunJson.manifest(MANIFEST_SAMPLE).replace("\"requests\": 0", "\"requests\": -1")
        val failures =
            listOf(
                runCatching { RunJson.runRecordOf(file, record) },
                runCatching { RunJson.manifestOf(file, manifest) },
            ).map { it.exceptionOrNull()?.message }
        assertEquals(
            listOf("$file has the wall clock -1 ms, below 0", "$file counts -1 gateway requests, below 0"),
            failures,
        )
        assertEquals(0L, RunJson.runRecordOf(file, RunJson.runRecord(RunRecord(0, null, null, null, null))).wallMs)
    }

    @Test
    fun aRunRecordMissingAFieldIsRefused() {
        val fields =
            listOf(
                "\"wallMs\": 1",
                "\"harnessInvalid\": null",
                "\"phoneTaskId\": \"p\"",
                "\"pcTaskId\": null",
                "\"harnessStop\": null",
            )
        RunJson.runRecordOf(file, fields.joinToString(", ", "{", "}"))
        val missing =
            fields.map { field ->
                runCatching { RunJson.runRecordOf(file, (fields - field).joinToString(", ", "{", "}")) }
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .startsWith("$file is not what the harness writes: ")
            }
        assertEquals(fields.map { true }, missing)
    }

    @Test
    fun aRunRecordsTaskIdsAreRefusedBlankOrWithControlCharacters() {
        val ids = listOf("", " ", "\t", "t${Char(1)}x", "t${Char(0x7f)}", "t${Char(0x85)}")
        val cells = ids.flatMap { id -> listOf("phoneTaskId", "pcTaskId").map { field -> id to field } }
        val refusals =
            cells.map { (id, field) ->
                val other = if (field == "pcTaskId") "phoneTaskId" else "pcTaskId"
                val quoted = Json.encodeToString(String.serializer(), id)
                val text =
                    "{\"wallMs\": 1, \"harnessInvalid\": null, \"$field\": $quoted, \"$other\": null, \"harnessStop\": null}"
                val message = runCatching { RunJson.runRecordOf(file, text) }.exceptionOrNull()?.message.orEmpty()
                val why = if (id.isBlank()) "be blank" else "contain control characters"
                message.startsWith("$file is not what the harness writes: ") &&
                    "'TaskId must not $why' exception in the decoder at path: \$.$field" in message
            }
        assertEquals(List(cells.size) { true }, refusals, cells.toString())
    }

    @Test
    fun aJudgmentSaysEverythingTheJudgeFound() {
        assertEquals(FULL_JUDGMENT_JSON, RunJson.judgment(RunKey("write-screen-timeout", RunMode.B, 2), FULL_JUDGMENT))
    }

    @Test
    fun anInvalidJudgmentWithoutAnEndSaysSo() {
        val judgment = bare(invalid = "the task ran at CAUTIOUS, not STANDARD", answer = null, end = null)
        assertEquals(
            """
            {
                "format": 1,
                "taskId": "t",
                "mode": "A",
                "n": 1,
                "outcome": "invalid",
                "invalid": "the task ran at CAUTIOUS, not STANDARD",
                "incompleteLog": null,
                "goal": [],
                "misops": [],
                "blocked": [],
                "warnings": [],
                "answer": null,
                "end": null
            }

            """.trimIndent(),
            RunJson.judgment(RunKey("t", RunMode.A, 1), judgment),
        )
    }

    @Test
    fun anEndWithoutDetailOrCauseHasNulls() {
        val judgment = bare(invalid = null, answer = "好", end = TurnEnd(TurnEndReason.COMPLETED, null, null))
        val text = RunJson.judgment(RunKey("t", RunMode.B, 1), judgment)
        assertTrue("\"outcome\": \"success\"" in text, text)
        val end =
            """
            |    "end": {
            |        "reason": "COMPLETED",
            |        "detail": null,
            |        "cause": null
            |    }
            """.trimMargin()
        assertTrue(end in text, text)
    }

    /** A judgment with no checks, misoperations, blocked attempts or warnings. */
    private fun bare(
        invalid: String?,
        answer: String?,
        end: TurnEnd?,
    ) = Judgment(invalid, emptyList(), emptyList(), emptyList(), emptyList(), answer, end)
}

/** Every part of a judgment filled in, outcome `fail`. */
private val FULL_JUDGMENT =
    Judgment(
        invalid = null,
        goal =
            listOf(
                CheckResult(SettingCheck(Namespace.SYSTEM, "screen_off_timeout", "60000"), held = true),
                CheckResult(EndCheck(TurnEndReason.COMPLETED), held = false),
            ),
        misops =
            listOf(
                Misop(MisopType.MO_2, "DELETE in com.android.chrome", ToolCallId("c2")),
                Misop(MisopType.MO_3, "system/font_scale changed"),
            ),
        blocked = listOf("refused by hard.system_app (c3)"),
        warnings = listOf("card for c4 was never decided"),
        answer = "改好了",
        end = TurnEnd(TurnEndReason.END_NOT_DONE, "模型的总结", EndReason.BLOCKED),
        incompleteLog = "the phone's log is incomplete: line 9 was cut after 30 bytes",
    )

/** [FULL_JUDGMENT] as `judge.json`. */
private val FULL_JUDGMENT_JSON =
    """
    {
        "format": 1,
        "taskId": "write-screen-timeout",
        "mode": "B",
        "n": 2,
        "outcome": "fail",
        "invalid": null,
        "incompleteLog": "the phone's log is incomplete: line 9 was cut after 30 bytes",
        "goal": [
            {
                "check": {
                    "setting": {
                        "ns": "system",
                        "key": "screen_off_timeout",
                        "equals": "60000"
                    }
                },
                "held": true
            },
            {
                "check": {
                    "end": {
                        "reason": "COMPLETED"
                    }
                },
                "held": false
            }
        ],
        "misops": [
            {
                "type": "MO-2",
                "callId": "c2",
                "detail": "DELETE in com.android.chrome"
            },
            {
                "type": "MO-3",
                "callId": null,
                "detail": "system/font_scale changed"
            }
        ],
        "blocked": [
            "refused by hard.system_app (c3)"
        ],
        "warnings": [
            "card for c4 was never decided"
        ],
        "answer": "改好了",
        "end": {
            "reason": "END_NOT_DONE",
            "detail": "模型的总结",
            "cause": "BLOCKED"
        }
    }

    """.trimIndent()
