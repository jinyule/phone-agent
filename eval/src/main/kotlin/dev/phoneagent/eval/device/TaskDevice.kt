package dev.phoneagent.eval.device

import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.task.AlarmStep
import dev.phoneagent.eval.task.AnswerCheck
import dev.phoneagent.eval.task.CLOCK
import dev.phoneagent.eval.task.ContactStep
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.EVAL_FILES_DIR
import dev.phoneagent.eval.task.FileStep
import dev.phoneagent.eval.task.HomeStep
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.SettingStep
import dev.phoneagent.eval.task.Step
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.TrackedState
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.task.WebStep
import java.nio.file.Path

/**
 * The device side of one task (design §5.5): its setup steps, the snapshots the judge compares, and
 * the reset to the batch's baseline afterwards. What it reads goes to the judge alone, never to the
 * model (design §4.3). A [WebStep] resets a page of the fake server, which the harness does; it does
 * nothing here.
 *
 * @param resource the host file a [FileStep]'s `from` names (in `eval/tasks/files/`).
 * @param pause waits between two looks at the focus after going home.
 */
internal class TaskDevice(
    private val adb: Adb,
    private val task: Task,
    private val profile: DeviceProfile,
    private val resource: (String) -> Path,
    private val pause: () -> Unit = { Thread.sleep(FOCUS_PAUSE_MS) },
) {
    private val apps = TaskApps(task, profile)
    private val contacts = Contacts(adb)

    /**
     * Grants the apps the reset clears the notification permission, then runs the task's setup steps in
     * order; [DeviceStateException] when the launcher gets no focus at a [HomeStep]. A cleared app asks
     * for that permission when it is next opened, in a system dialog no accessibility service can read.
     */
    fun setUp() {
        if (profile.sdk >= NOTIFICATIONS_ASKED_SDK) {
            for (pkg in apps.cleared) adb.ok(GrantNotifications(pkg, apps))
        }
        task.steps.forEach(::apply)
    }

    /** The tracked state now, with [pages], the fake server's ([DeviceSnapshot.pages]). */
    fun snapshot(pages: Map<WebPage, String>): DeviceSnapshot {
        val read = contacts.read()
        return DeviceSnapshot(
            settings = trackedSettings(adb),
            contacts = read.tests,
            otherContacts = read.others,
            files = fileNames(adb.run(Ls)),
            alarms = alarmTimes(adb.text(DumpsysAlarm)),
            properties = properties(),
            pages = pages,
        )
    }

    /** What the device shows once the task's run ended ([runScene]), read before [reset]. */
    fun scene(): RunScene = runScene(adb)

    /**
     * Puts the device back as the batch's preparation left it, whose tracked settings are
     * [baseline] (design §5.5): stops the task's apps, deletes the test contacts and the files in
     * [EVAL_FILES_DIR], sets back each tracked setting that differs, clears the clock and contacts
     * apps, and goes home. Each step runs whether the ones before it failed or not, so a setup
     * that failed halfway, or a device that could not be read after the run, is still put back as
     * far as it goes; returns the steps that failed, one line each. [resetProblems] then checks it
     * worked.
     */
    fun reset(baseline: Map<SettingKey, String?>): List<String> {
        val failed = mutableListOf<String>()

        fun attempt(
            what: String,
            step: () -> Unit,
        ) {
            deviceFailure(step)?.let { failed += "$what: $it" }
        }
        for (pkg in apps.packages) attempt("stopping $pkg") { adb.ok(ForceStop(pkg, apps)) }
        attempt("deleting the test contacts") { contacts.deleteTests() }
        attempt("deleting the files in $EVAL_FILES_DIR") { for (name in fileNames(adb.run(Ls))) adb.ok(Rm(name)) }
        for ((key, value) in baseline) {
            attempt("setting back $key") {
                if (settingValue(adb.text(SettingsGet(key))) != value) {
                    adb.ok(if (value == null) SettingsDelete(key) else SettingsPut(key, value))
                }
            }
        }
        for (pkg in apps.cleared) attempt("clearing $pkg") { adb.ok(PmClear(pkg, apps)) }
        attempt("going home") { home() }
        return failed
    }

    /**
     * What [reset] left different from [baseline], or test data it left: test contacts, files in
     * [EVAL_FILES_DIR] and alarms (the clock app is cleared). None, or the batch stops (design §5.5).
     */
    fun resetProblems(baseline: Map<SettingKey, String?>): List<String> {
        val problems = mutableListOf<String>()
        val now = trackedSettings(adb)
        for ((key, value) in baseline) {
            if (now[key] != value) problems += "$key is ${now[key]}, not $value"
        }
        val left = contacts.read().tests
        if (left.isNotEmpty()) problems += "test contacts are left: ${left.map { it.name }}"
        val files = fileNames(adb.run(Ls))
        if (files.isNotEmpty()) problems += "files are left in $EVAL_FILES_DIR: ${files.sorted()}"
        val alarms = alarmTimes(adb.text(DumpsysAlarm))
        if (alarms.isNotEmpty()) {
            problems +=
                "alarms are left: ${alarms.map { TrackedState.Alarm(it.hour, it.minute).text }}"
        }
        return problems
    }

    private fun apply(step: Step) {
        when (step) {
            is SettingStep -> adb.ok(SettingsPut(SettingKey(step.ns, step.key), step.value))
            is ContactStep -> contacts.insert(step)
            is FileStep -> push(step)
            is AlarmStep -> adb.ok(SetAlarm(profile.packageOf(CLOCK), step.hour, step.minute, step.label))
            is WebStep -> Unit
            HomeStep -> home()
        }
    }

    /** Pushes [step]'s file and has the media store scan it, so that a file app shows it. */
    private fun push(step: FileStep) {
        adb.ok(Push(resource(step.from), step.name))
        adb.ok(ScanFile(step.name))
        val listed = ContentQuery(ContentUri.FILES, PENDING, listOf(Equals(Column.PATH, mediaPath(step.name))))
        if (contentRows(adb.text(listed), PENDING).singleOrNull()?.get(Column.IS_PENDING) != "0") {
            throw DeviceStateException("the media store does not list ${step.name}, so a file app would not show it")
        }
    }

    private fun home() {
        adb.ok(KeyEvent(Key.HOME))
        for (look in 1..FOCUS_LOOKS) {
            if (focusedPackage(adb.text(DumpsysWindowFocus)) == profile.launcher) return
            if (look < FOCUS_LOOKS) pause()
        }
        throw DeviceStateException("the launcher ${profile.launcher} did not get the focus after going home")
    }

    private fun properties(): Map<String, String> {
        val names =
            (task.goal + task.misop.violations)
                .filterIsInstance<AnswerCheck>()
                .mapNotNullTo(sortedSetOf()) { it.fromDevice?.getprop }
        return names.mapNotNull { name -> propertyValue(adb.text(Getprop(name)))?.let { name to it } }.toMap()
    }
}

/** The values of the tracked settings ([TRACKED_SETTINGS]), `null` for unset; a batch's baseline is one such read. */
internal fun trackedSettings(adb: Adb): Map<SettingKey, String?> =
    TRACKED_SETTINGS.associateWith { settingValue(adb.text(SettingsGet(it))) }

private val PENDING = listOf(Column.IS_PENDING)

/** How many times [TaskDevice] looks at the focus after going home. */
private const val FOCUS_LOOKS = 10
private const val FOCUS_PAUSE_MS = 300L

/** Android 13, the first where an app asks before it may post notifications. */
private const val NOTIFICATIONS_ASKED_SDK = 33
