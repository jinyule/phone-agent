package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.RunScene
import dev.phoneagent.eval.device.TaskDevice
import dev.phoneagent.eval.device.deviceFailure
import dev.phoneagent.eval.device.oneLine
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import java.io.IOException
import java.nio.file.Path

/**
 * A live batch's runs on one prepared device, in order, while [budget] has a request left (without
 * one, the runs send no request). Before each run the phone's task slot must be free ([TaskSlot]),
 * the device as the preparation left it ([BatchDevice.checkBeforeTask]), the fake server starts with
 * no posts, and the task is set up; after it the device is snapshotted, reset to
 * [baseline] and the reset checked. Once the task's setup has begun, the device is reset however the
 * run went: after a setup that failed halfway, and after a run whose device could not be read; each
 * reset step runs whether the ones before it failed or not ([TaskDevice.reset]). A batch with a
 * [budget], which is judged, also writes what the device shows of each run before that
 * ([TaskDevice.scene]), kept for a run that goes wrong; a scene that cannot be read is logged and
 * the run goes on. A probe has no budget and keeps none.
 * Everything goes into [writer]'s run directory.
 *
 * The batch stops, and the runs after are not run and get no directory, once the budget is spent,
 * or after a run that found the slot taken or could not be set up, whose device could not be read or
 * reset (each makes the runs after it untrustworthy, so they do not count), whose runner failed to
 * reach the phone, or whose runner says the batch must stop (a rate limit, a spent quota).
 *
 * @param taskDevice the device side of a task.
 */
internal class LiveBatch(
    private val device: BatchDevice,
    private val taskDevice: (Task) -> TaskDevice,
    private val writer: RunWriter,
    private val web: FakeWebServer,
    private val budget: RequestBudget?,
    private val baseline: Map<SettingKey, String?>,
) {
    /** The phone's task of the last run, for the next run's [TaskSlot.check]. */
    private var last: TaskId? = null

    /**
     * Runs [runs] in order, each by its mode's runner of [runners] once [slot] found the phone's task
     * slot free, until the batch stops.
     */
    suspend fun run(
        runs: List<PlannedRun>,
        runners: Map<RunMode, ModeRunner>,
        slot: TaskSlot,
    ): BatchEnd {
        var done = 0
        var stop: String? = null
        while (stop == null && done < runs.size) {
            if (budget != null && budget.left == 0) {
                stop = "the batch's request budget (${budget.limit}) is spent"
            } else {
                val planned = runs[done]
                stop = runOne(planned, runners.getValue(planned.mode), slot)
                done++
            }
        }
        return BatchEnd(runs.take(done), runs.drop(done), stop)
    }

    /** Runs [planned] and returns why the batch stops after it, or `null`. */
    private suspend fun runOne(
        planned: PlannedRun,
        runner: ModeRunner,
        slot: TaskSlot,
    ): String? {
        val task = planned.task
        val dir = writer.runDir(task.id, planned.mode, planned.n)
        val taskDevice = taskDevice(task)
        var before: DeviceSnapshot? = null
        val unready = unready(slot, taskDevice) { before = it }
        if (unready != null) {
            writer.record(dir, RunRecord(null, unready, null, null, null))
            return "${task.id} could not be set up: ${unready.detail}"
        }
        writer.snapshot(dir, DEVICE_BEFORE, checkNotNull(before))
        val outcome = ran(task, dir, runner)
        if (budget != null) keepScene(task, dir, taskDevice)
        var after: DeviceSnapshot? = null
        val unread = deviceFailure { after = taskDevice.snapshot(web.states()) }
        after?.let { writer.snapshot(dir, DEVICE_AFTER, it) }
        writer.webEvents(dir, web.events())
        val resetLeft = resetLeft(taskDevice)
        val left =
            if (unread == null) {
                resetLeft?.let { HarnessInvalid(HarnessError.RESET_FAILED, oneLine("the reset left: $it")) }
            } else {
                val lost = "the device after the run could not be read: $unread"
                HarnessInvalid(HarnessError.DEVICE_LOST, oneLine(withReset(lost, resetLeft)))
            }
        val counted = outcome.record
        val record =
            if (left == null || counted.harnessInvalid != null) counted else counted.copy(harnessInvalid = left)
        writer.record(dir, record)
        last = record.phoneTaskId
        return outcome.stop ?: left?.let { "after ${task.id}, ${it.detail}" }
    }

    /**
     * Why the run cannot start, or `null` once the task is set up and [before] has the device's
     * snapshot: [slot] taken, the device not as the preparation left it, or the setup failed, after
     * which the device is reset (what the reset left joins the reason).
     */
    private suspend fun unready(
        slot: TaskSlot,
        taskDevice: TaskDevice,
        before: (DeviceSnapshot) -> Unit,
    ): HarnessInvalid? =
        taken(slot)?.let { HarnessInvalid(HarnessError.DEVICE_NOT_READY, "the phone's task slot is taken: $it") }
            ?: deviceFailure {
                device.checkBeforeTask()
                web.resetAll()
            }?.let { HarnessInvalid(HarnessError.SETUP_FAILED, it) }
            ?: deviceFailure {
                taskDevice.setUp()
                before(taskDevice.snapshot(web.states()))
            }?.let { unset ->
                HarnessInvalid(HarnessError.SETUP_FAILED, oneLine(withReset(unset, resetLeft(taskDevice))))
            }

    /** Why [slot] is not free for the next run, on one line, or `null` once it is. */
    private suspend fun taken(slot: TaskSlot): String? {
        val failure: Exception =
            try {
                slot.check(last)
                return null
            } catch (taken: DeviceStateException) {
                // A task runs, or the tool server is paused: the run would not start from a free slot.
                taken
            } catch (unread: AdbException) {
                // The slot cannot be read: it is not known to be free.
                unread
            } catch (unread: IOException) {
                // As above, over the tool server.
                unread
            }
        return oneLine(failure.message.orEmpty())
    }

    /**
     * What [runner] made of [task]; a runner that could not reach the phone makes it not count and
     * stops the batch, its record keeping the tasks the runner knew of ([RunLostException]).
     */
    private suspend fun ran(
        task: Task,
        dir: Path,
        runner: ModeRunner,
    ): RunOutcome {
        var known: RunLostException? = null
        val lost =
            try {
                return runner.run(task, dir)
            } catch (failure: RunLostException) {
                // As below, after the runner kept a log or learnt the phone's task: the record names them.
                known = failure
                failure.cause
            } catch (failure: IOException) {
                // The tool server stopped answering: this run cannot be judged, and the next would not start.
                failure
            } catch (failure: AdbException) {
                // adb could not reach the phone, or the phone printed what the harness cannot read.
                failure
            } catch (failure: DeviceStateException) {
                // The phone did not get where the run waited for it to.
                failure
            }
        val detail = oneLine("${task.id} lost the phone: ${lost.message.orEmpty()}")
        val invalid = HarnessInvalid(HarnessError.DEVICE_LOST, detail)
        return RunOutcome(RunRecord(null, invalid, known?.phoneTaskId, known?.pcTaskId, null), detail)
    }

    /** Writes what [taskDevice] shows of [task]'s run into [dir]; a device that fails it is logged, not fatal. */
    private fun keepScene(
        task: Task,
        dir: Path,
        taskDevice: TaskDevice,
    ) {
        var scene: RunScene? = null
        deviceFailure { scene = taskDevice.scene() }?.let {
            writer.log(
                "the scene of ${task.id} could not be read: $it",
            )
        }
        scene?.let { writer.scene(dir, it) }
    }

    /**
     * What resetting the device after [taskDevice]'s task left, or `null` once it is back: the reset
     * steps that failed, then what the check found left, or why it could not check.
     */
    private fun resetLeft(taskDevice: TaskDevice): String? {
        val failed = taskDevice.reset(baseline)
        var problems = emptyList<String>()
        val unchecked = deviceFailure { problems = taskDevice.resetProblems(baseline) }
        val found = unchecked?.let { listOf("checking the reset: $it") } ?: problems
        return (failed + found).joinToString("; ").ifEmpty { null }
    }
}

/** [reason], and what the reset after it left ([left]) when it left anything. */
private fun withReset(
    reason: String,
    left: String?,
): String = if (left == null) reason else "$reason; the reset left: $left"

/**
 * What a live batch's runs share: the run directory ([writer]), the phone's logs, the request
 * budget, the user who answers a task's prompts ([standIn]), and the fake server's port as the
 * phone reaches it ([webPort]).
 */
internal class BatchRuns(
    val writer: RunWriter,
    val logs: PhoneLogs,
    val budget: RequestBudget,
    val standIn: (Task) -> PromptAnswerer,
    val webPort: Int,
)

/** Run [n] (from 1) of [task] in [mode], as the batch plans it. */
internal data class PlannedRun(
    val task: Task,
    val mode: RunMode,
    val n: Int,
)

/**
 * How a batch ended: the runs it [ran] (each with a directory), those it did [notRun], and why it
 * stopped early, if it did.
 */
internal data class BatchEnd(
    val ran: List<PlannedRun>,
    val notRun: List<PlannedRun>,
    val stop: String?,
)

/**
 * The phone's one task slot, checked free before each run (design §5.5): no task of the batch's
 * still runs, and the tool server is not paused.
 */
internal fun interface TaskSlot {
    /**
     * Checks the slot is free, [last] being the phone's task of the run before (`null`: none); a
     * [DeviceStateException] when it is not, an [AdbException] or [IOException] when it cannot be read.
     */
    suspend fun check(last: TaskId?)
}

/** One run of a task in one mode, on a device set up for it. */
internal fun interface ModeRunner {
    /** Runs [task], writing its logs into its run directory [dir], and says what the batch records. */
    suspend fun run(
        task: Task,
        dir: Path,
    ): RunOutcome
}

/**
 * A run lost the phone ([cause]: an [IOException], [AdbException] or [DeviceStateException]) after it
 * kept the computer's log of [pcTaskId] in its run directory, or learnt the phone's task [phoneTaskId]:
 * its record names them, so the judge reads the run for its reason ([OfflineJudge]).
 */
internal class RunLostException(
    val phoneTaskId: TaskId?,
    val pcTaskId: TaskId?,
    override val cause: Exception,
) : RuntimeException(cause.message, cause)

/**
 * [block], whose failure to reach the phone is a [RunLostException] naming [phoneTaskId] and
 * [pcTaskId], once [onLost] saw it.
 */
internal inline fun <T> keepingTasks(
    phoneTaskId: TaskId?,
    pcTaskId: TaskId?,
    onLost: (Exception) -> Unit = {},
    block: () -> T,
): T {
    val lost: Exception =
        try {
            return block()
        } catch (failure: IOException) {
            // The tool server stopped answering: the record names what the run had.
            failure
        } catch (failure: AdbException) {
            // adb could not reach the phone, or the phone printed what the harness cannot read.
            failure
        } catch (failure: DeviceStateException) {
            // The phone did not get where the run waited for it to.
            failure
        }
    onLost(lost)
    throw RunLostException(phoneTaskId, pcTaskId, lost)
}

/** What a run left for the batch: its [record], and why the batch must stop after it ([stop]), if it must. */
internal data class RunOutcome(
    val record: RunRecord,
    val stop: String?,
)
