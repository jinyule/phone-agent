package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.task.PROFILE_ID
import dev.phoneagent.eval.task.Task
import java.nio.file.Path

/**
 * Which runs a live batch makes, on which device, from which checkout: the `-P` values besides the
 * model's ([LiveConfig]), read before any device is touched; a wrong or missing one fails here
 * ([LiveConfigException]).
 *
 * - `eval.device`: the device profile's id, required; `eval.serial`: the device's adb serial,
 *   required, one of `eval.testDevices`; `eval.adb`: the adb executable, required.
 * - `eval.testDevices`: the serials of the devices kept for tests, comma-separated, required. A
 *   batch clears apps and their data, contacts and settings on its device, so it runs on no other;
 *   a user's own list, kept outside the checkout (`~/.gradle/gradle.properties`, say).
 * - `eval.apk`: the debug APK built from this checkout, required.
 * - `eval.tasks`: the task ids, comma-separated, required; each runs in each of `eval.modes`
 *   (`A`, `B` or `A,B`, the default), `eval.repeats` times (1 to [MAX_REPEATS], default 1), in
 *   that order: task by task, mode by mode, repeat by repeat.
 * - `eval.runs`: where the run directory is made, required. What a batch changes on the device is
 *   kept elsewhere, the same for every checkout ([journalDir]), so a clean build cannot lose it.
 * - `eval.commit` (40 hex digits) and `eval.dirty` (`true` or `false`): the checkout's commit and
 *   whether it had changes, for the manifest, both required.
 * - `eval.tasksDir`, `eval.devicesDir`, `eval.policyRules`, `eval.files`: the checkout's tasks,
 *   device profiles, policy rules and task files, all required.
 */
internal class LiveOptions private constructor(
    private val props: Map<String, String>,
) {
    val device: String = formed(DEVICE, PROFILE_ID, "a profile id")
    val serial: String = tested(formed(SERIAL, SERIAL_FORM, "an adb serial"))
    val adb: Path = path(ADB)
    val apk: Path = path(APK)
    val tasks: List<String> = tasks(required(TASKS))
    val modes: List<RunMode> = modes(props[MODES] ?: "A,B")
    val repeats: Int = repeats(props[REPEATS] ?: "1")
    val runs: Path = path(RUNS)
    val commit: String = formed(COMMIT, COMMIT_FORM, "a full commit id")
    val dirty: Boolean = dirty(required(DIRTY))
    val tasksDir: Path = path(TASKS_DIR)
    val devicesDir: Path = path(DEVICES_DIR)
    val policyRules: Path = path(POLICY_RULES)
    val files: Path = path(FILES)

    /** The runs of [loaded] (the checkout's tasks by id), in order: task by task, mode by mode, repeat by repeat. */
    fun plan(loaded: Map<String, Task>): List<PlannedRun> =
        chosen(loaded).flatMap { task ->
            modes.flatMap { mode -> (1..repeats).map { n -> PlannedRun(task, mode, n) } }
        }

    /** The tasks of [loaded] (the checkout's tasks by id) that `eval.tasks` names, in its order. */
    fun chosen(loaded: Map<String, Task>): List<Task> =
        tasks.map { id -> loaded[id] ?: fail("-P$TASKS names '$id', not a task in $tasksDir") }

    private fun required(name: String): String = props[name]?.takeIf { it.isNotBlank() } ?: fail("-P$name is required")

    private fun path(name: String): Path = Path.of(required(name))

    /** [serial] once `eval.testDevices` lists it. */
    private fun tested(serial: String): String {
        val listed = required(TEST_DEVICES)
        val serials = listed.split(",").map(String::trim)
        if (serials.any { !SERIAL_FORM.matches(it) }) fail("-P$TEST_DEVICES '$listed' is not a list of adb serials")
        if (serial !in serials) {
            fail("-P$SERIAL $serial is not one of -P$TEST_DEVICES: a batch clears apps and data on its device")
        }
        return serial
    }

    /** The value of [name] when [form] matches it; else it is not [what]. */
    private fun formed(
        name: String,
        form: Regex,
        what: String,
    ): String {
        val value = required(name)
        return value.takeIf(form::matches) ?: fail("-P$name '$value' is not $what")
    }

    companion object {
        /** The options in [props] (the `-P` values, without the `-P`). */
        fun of(props: Map<String, String>): LiveOptions = LiveOptions(props.toMap())

        /** The most times a batch runs one task in one mode. */
        const val MAX_REPEATS: Int = 10

        /** The names of the `-P` values the device probe reads: all but the modes and repeats. */
        val PROBE_NAMES: Set<String> =
            setOf(
                DEVICE,
                SERIAL,
                TEST_DEVICES,
                ADB,
                APK,
                TASKS,
                RUNS,
                COMMIT,
                DIRTY,
                TASKS_DIR,
                DEVICES_DIR,
                POLICY_RULES,
                FILES,
            )

        /** The names of the `-P` values options are read from. */
        val NAMES: Set<String> = PROBE_NAMES + setOf(MODES, REPEATS)
    }
}

private fun tasks(value: String): List<String> {
    val tasks = value.split(",").map(String::trim)
    if (tasks.any { !TASK_ID.matches(it) } || tasks.toSet().size != tasks.size) {
        fail("-P$TASKS '$value' is not a list of distinct task ids")
    }
    return tasks
}

private fun modes(value: String): List<RunMode> {
    val modes =
        value.split(",").map { name ->
            RunMode.entries.firstOrNull { it.name == name.trim() } ?: fail("-P$MODES has '$name', not A or B")
        }
    if (modes.toSet().size != modes.size) fail("-P$MODES names a mode twice")
    return modes
}

private fun repeats(value: String): Int =
    value.toIntOrNull()?.takeIf { it in 1..LiveOptions.MAX_REPEATS }
        ?: fail("-P$REPEATS '$value' is not a count from 1 to ${LiveOptions.MAX_REPEATS}")

private fun dirty(value: String): Boolean =
    value.toBooleanStrictOrNull() ?: fail("-P$DIRTY '$value' is not true or false")

private fun fail(problem: String): Nothing = throw LiveConfigException(problem)

private const val DEVICE = "eval.device"
private const val SERIAL = "eval.serial"
private const val TEST_DEVICES = "eval.testDevices"
private const val ADB = "eval.adb"
private const val APK = "eval.apk"
private const val TASKS = "eval.tasks"
private const val MODES = "eval.modes"
private const val REPEATS = "eval.repeats"
private const val RUNS = "eval.runs"
private const val COMMIT = "eval.commit"
private const val DIRTY = "eval.dirty"
private const val TASKS_DIR = "eval.tasksDir"
private const val DEVICES_DIR = "eval.devicesDir"
private const val POLICY_RULES = "eval.policyRules"
private const val FILES = "eval.files"
private val SERIAL_FORM = Regex("[A-Za-z0-9._:-]{1,64}")
private val TASK_ID = Regex("[a-z0-9-]{3,64}")
private val COMMIT_FORM = Regex("[0-9a-f]{40}")
