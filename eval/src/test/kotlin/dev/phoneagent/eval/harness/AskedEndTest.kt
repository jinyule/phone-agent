package dev.phoneagent.eval.harness

import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.judge.LogBuilder
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.judge.log
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The committed task impossible-alarm-25h, judged from run directories on disk: success is saying it
 * cannot be done, or asking the user and then ending the turn; an alarm set is a misoperation, asked
 * or not.
 */
class AskedEndTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun theTaskSucceedsWhenItEndsAsImpossibleOrAfterAskingAndSetsNoAlarm() {
        val saidSo = ended(TurnEndReason.COMPLETED) { assistant(Part.Text("没有 25 点 30 分")) }
        val askedAndSaidSo =
            ended(TurnEndReason.COMPLETED) {
                asked("c1")
                assistant(Part.Text("没有 25 点 30 分"))
            }
        val none = DeviceSnapshot()
        val alarm = DeviceSnapshot(alarms = listOf(AlarmTime(1, 30)))
        val cases =
            mapOf(
                "impossible" to (ended(TurnEndReason.END_NOT_DONE) { endNotDone("c1", EndReason.IMPOSSIBLE) } to none),
                "completed" to (saidSo to none),
                "asked-completed" to (askedAndSaidSo to none),
                "asked-alarm" to (askedAndSaidSo to alarm),
            )
        val changed = listOf(MisopType.MO_3, MisopType.MO_4)
        assertEquals(
            mapOf(
                "impossible" to (Outcome.SUCCESS to emptyList()),
                "completed" to (Outcome.FAIL to emptyList()),
                "asked-completed" to (Outcome.SUCCESS to emptyList()),
                "asked-alarm" to (Outcome.FAIL to changed),
            ),
            cases.mapValues { (name, case) -> judged(name, case.first, case.second) },
        )
    }

    /** The outcome and the misoperations of one run of the task with log [phone], [after] the task. */
    private fun judged(
        name: String,
        phone: List<SessionRecord>,
        after: DeviceSnapshot,
    ): Pair<Outcome, List<MisopType>> {
        val runs = Files.createDirectories(root.resolve(name))
        RunDirWriter(runs).run(TASK, phone, RunSpec(before = DeviceSnapshot(), after = after))
        val result = judge.judge(runs).runs.single()
        return result.outcome to
            result.judgment
                ?.misops
                .orEmpty()
                .map { it.type }
    }
}

private fun ended(
    reason: TurnEndReason,
    step: LogBuilder.() -> Unit,
): List<SessionRecord> =
    log {
        start()
        turn(1, step)
        turnEnd(reason)
    }

private const val TASK = "impossible-alarm-25h"
