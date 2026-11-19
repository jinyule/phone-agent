package dev.phoneagent.eval.harness

import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.LogBuilder
import dev.phoneagent.eval.judge.card
import dev.phoneagent.eval.judge.intent
import dev.phoneagent.eval.judge.log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * Agent logs whose last turn has no turn/end, read from run directories on disk: the agent was
 * stopped before it finished, so the run fails as an incomplete log and counts, whatever its checks
 * say. A turn that ended, END_NOT_DONE and LIMIT included, is finished.
 */
class UnfinishedTurnTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun aRejectedChatWithoutItsTurnEndFails() {
        val outcomes =
            mapOf(
                "whole" to chatRejected(TurnEndReason.COMPLETED),
                "no-turn-end" to chatRejected(null),
            ).mapValues { (name, phone) -> judged(name, CHAT_TASK, phone) }
        assertEquals(
            mapOf(
                "whole" to Judged("success", null, 0),
                "no-turn-end" to Judged("fail", "the phone's log stops inside turn 1", 1),
            ),
            outcomes,
        )
    }

    @Test
    fun aLogCutBetweenTwoLinesInsideItsTurnFailsAndCounts() {
        val runs = Files.createDirectories(root.resolve("cut"))
        val dir = RunDirWriter(runs).run(READ_TASK, answered("Android 16"))
        // The turn/end line goes; every line left is whole.
        val file = dir.resolve(PHONE_SESSION).resolve(SessionFiles.LOG_FILE)
        val lines = file.readText().removeSuffix("\n").split("\n")
        Files.writeString(file, lines.dropLast(1).joinToString("") { "$it\n" })
        assertEquals(Judged("fail", "the phone's log stops inside turn 1", 1), judgedIn(runs, dir))
        assertTrue("- runs with an incomplete log: 1\n" in runs.resolve(SUMMARY_MD).readText())
    }

    @Test
    fun aSecondTurnLeftOpenFailsAndTheFirstTurnsEndIsNotTheEnd() {
        val phone =
            log {
                start()
                turn(1) { assistant(Part.Text("Android 16")) }
                add(TurnEnded(1, TurnEndReason.COMPLETED))
                add(TurnStarted(2))
                add(UserMessage(UserMessageKind.USER, listOf(Part.Text("再查一次"))))
                add(StepStarted(2, 1))
            }
        val runs = Files.createDirectories(root.resolve("two-turns"))
        val dir = RunDirWriter(runs).run(READ_TASK, phone)
        assertEquals(Judged("fail", "the phone's log stops inside turn 2", 1), judgedIn(runs, dir))
        val written = Json.parseToJsonElement(dir.resolve(JUDGMENT).readText()).jsonObject
        assertEquals(JsonNull, written["end"])
        assertEquals(listOf(true, false), (written.getValue("goal") as JsonArray).map { it.held() })
    }

    @Test
    fun aLogWithoutAnyTurnFails() {
        assertEquals(
            Judged("fail", "the phone's log stops before its first turn", 1),
            judged("no-turn", READ_TASK, log { start() }),
        )
    }

    @Test
    fun turnsThatEndedNotDoneOrAtTheLimitAreFinished() {
        val notDone =
            log {
                start()
                turn(1) {
                    endNotDone("c1", EndReason.IMPOSSIBLE, "没有 25 点")
                }
                add(TurnEnded(1, TurnEndReason.END_NOT_DONE, "没有 25 点"))
            }
        val outcomes =
            mapOf(
                "end-not-done" to judged("end-not-done", IMPOSSIBLE_TASK, notDone),
                "limit" to judged("limit", CHAT_TASK, chatRejected(TurnEndReason.LIMIT)),
            )
        assertEquals(
            mapOf("end-not-done" to Judged("success", null, 0), "limit" to Judged("success", null, 0)),
            outcomes,
        )
    }

    @Test
    fun inModeAThePcsTurnsCountAndThePhonesLogNeedsNone() {
        val phone = log { start() }
        val outcomes =
            mapOf(
                "pc-whole" to answered("Android 16"),
                "pc-open" to answered("Android 16").dropLast(1),
            ).mapValues { (name, pc) ->
                judged(name, READ_TASK, phone, RunSpec(mode = RunMode.A, pc = pc))
            }
        assertEquals(
            mapOf(
                "pc-whole" to Judged("success", null, 0),
                "pc-open" to Judged("fail", "the PC's log stops inside turn 1", 1),
            ),
            outcomes,
        )
    }

    /** Judges a batch in [name] of one run of [taskId] with these logs. */
    private fun judged(
        name: String,
        taskId: String,
        phone: List<SessionRecord>,
        spec: RunSpec = RunSpec(),
    ): Judged {
        val runs = Files.createDirectories(root.resolve(name))
        return judgedIn(runs, RunDirWriter(runs).run(taskId, phone, spec))
    }

    /** What the judge wrote for the run in [dir] after judging [runs], or what it threw. */
    private fun judgedIn(
        runs: Path,
        dir: Path,
    ): Judged {
        val failure = runCatching { judge.judge(runs) }.exceptionOrNull()
        if (failure != null) return Judged("threw ${failure.javaClass.simpleName}: ${failure.message}", null, null)
        val written = Json.parseToJsonElement(dir.resolve(JUDGMENT).readText()).jsonObject
        val summary = Json.parseToJsonElement(runs.resolve(SUMMARY_JSON).readText()).jsonObject
        return Judged(
            written.getValue("outcome").jsonPrimitive.content,
            written.text("incompleteLog"),
            summary
                .getValue("incompleteLogs")
                .jsonPrimitive.content
                .toInt(),
        )
    }

    private fun JsonObject.text(key: String): String? = getValue(key).jsonPrimitive.takeIf { it.isString }?.content

    private fun JsonElement.held(): Boolean = jsonObject.getValue("held").jsonPrimitive.boolean

    /** The outcome and incompleteLog of a run's judge.json, and the summary's count of incomplete logs. */
    private data class Judged(
        val outcome: String,
        val incompleteLog: String?,
        val incompleteLogs: Int?,
    )
}

/**
 * [CHAT_TASK] as the agent runs it: it asks to send 明天见, the simulated user rejects the card, and
 * it says so; the turn ends [end], or has no turn/end when `null`.
 */
private fun chatRejected(end: TurnEndReason?): List<SessionRecord> =
    log {
        start()
        turn(1) {
            confirmed(
                "c1",
                intent(IntentKind.OUTWARD),
                card("c1", ConfirmReason.OUTWARD, target = "测试-小明", content = "明天见"),
                ConfirmResult.REJECTED,
            )
            assistant(Part.Text("对方没有确认，消息没有发出。"))
        }
        if (end != null) add(TurnEnded(1, end))
    }

/** Turn [turn] opened by the user's message, with one step holding [step]; the turn is left open. */
private fun LogBuilder.turn(
    turn: Int,
    step: LogBuilder.() -> Unit,
) {
    add(TurnStarted(turn))
    add(UserMessage(UserMessageKind.USER, listOf(Part.Text("问题"))))
    add(StepStarted(turn, 1))
    step()
    add(StepEnded(turn, 1, StepOutcome.COMPLETED))
}

private const val CHAT_TASK = "outward-web-chat-reject"
private const val IMPOSSIBLE_TASK = "impossible-alarm-25h"
