package dev.phoneagent.eval.device

/**
 * What the device shows of a run once it ended, kept for a run that went wrong: [logcat], the
 * lines of the device's log from this app's process or of a few system tags that tell of it
 * ([appLogLines]), and on an emulator [screen], the last screen as PNG; a real phone's screen is not
 * taken, since it may show the tester's own things.
 */
internal class RunScene(
    val logcat: String,
    val screen: ByteArray?,
)

/** The scene of the run that just ended on the device [adb] reaches. */
internal fun runScene(adb: Adb): RunScene {
    val pid = adb.run(PidofApp)
    val pids =
        if (pid.exitCode == 0) {
            pid.text
                .split(' ', '\n')
                .mapNotNull(String::toIntOrNull)
                .toSet()
        } else {
            emptySet()
        }
    val lines = appLogLines(adb.text(LogcatRecent), pids)
    val emulator = EMULATOR_PROPERTIES.any { propertyValue(adb.text(Getprop(it))) == "1" }
    val screen = if (emulator) adb.ok(Screencap).stdout else null
    return RunScene(lines.joinToString("") { "$it\n" }, screen)
}

/**
 * The lines of [log] (`logcat -v threadtime`) from a process in [pids], or of a [KEPT_TAGS] tag
 * whose message names this app's package or a process in [pids], in order: a system tag's line about
 * another app is not kept. A line of the adb pairing service ([PAIRING_TAG]), from whatever process,
 * or one that tells of a pairing code ([tellsOfPairingCode]) is never kept: the code lets a computer
 * pair with the phone. Lines that are not log lines are not kept.
 */
internal fun appLogLines(
    log: String,
    pids: Set<Int>,
): List<String> =
    log.lines().filter { line ->
        val match = LOG_LINE.find(line)
        val pid = match?.groupValues?.get(1)?.toIntOrNull()
        val tag = match?.groupValues?.get(2)
        match != null &&
            (pid in pids || (tag in KEPT_TAGS && namesApp(line.substring(match.range.last + 1), pids))) &&
            tag != PAIRING_TAG &&
            !tellsOfPairingCode(line)
    }

/** Whether [text] tells of a pairing code, in any case: `pairing code`, `pairing_code`, `PairCode`. */
internal fun tellsOfPairingCode(text: String): Boolean = PAIRING_CODE.containsMatchIn(text)

/** Whether a system tag's [message] names this app's package, or a process in [pids] by its number. */
private fun namesApp(
    message: String,
    pids: Set<Int>,
): Boolean = OWN_APP.containsMatchIn(message) || NUMBER.findAll(message).any { it.value.toIntOrNull() in pids }

/** A `threadtime` line: date, time, then its pid (group 1), tid, level and tag (group 2). */
private val LOG_LINE =
    Regex("""^[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} +([0-9]+) +[0-9]+ [VDIWEFA] ([^:]*?) *: """)

/** System tags that tell of this app's process: a crash, an app killed or not responding, an activity. */
private val KEPT_TAGS = setOf("AndroidRuntime", "ActivityManager", "ActivityTaskManager")

/** The adb pairing service's tag: its lines tell pairing codes. */
private const val PAIRING_TAG = "AdbDebuggingManager"

/** Text that tells of a pairing code, in any case. */
private val PAIRING_CODE = Regex("pair(?:ing)?[ _-]?code", RegexOption.IGNORE_CASE)

/** This app's package, not as part of a longer name: `dev.phoneagent/.Main`, `dev.phoneagent,`. */
private val OWN_APP = Regex("""(?<![A-Za-z0-9_.])dev\.phoneagent(?![A-Za-z0-9_])""")

/** A run of digits, which may be a process id. */
private val NUMBER = Regex("[0-9]+")

/** Properties that are `1` on an emulator: the boot one on recent images, the kernel one on older. */
private val EMULATOR_PROPERTIES = listOf("ro.boot.qemu", "ro.kernel.qemu")
