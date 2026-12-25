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
    val screen = if (isEmulator(adb)) adb.ok(Screencap).stdout else null
    return RunScene(lines.joinToString("") { "$it\n" }, screen)
}

/**
 * The lines of [log] (`logcat -v threadtime`) from a process of this app, or of a [PID_FIELDS] tag
 * whose message names this app's package or a process of this app where that tag writes one
 * ([namesApp]), in order: a system tag's line about another app is not kept. This app's processes
 * are [pids], those running now; one that crashed, whose own crash line says it was this app's
 * ([crashedProcess]); and one the system started as this app's ([startedProcess]), from that line
 * on, as its id may have been another app's before. So the lines of one that crashed and is gone
 * are kept too. A line of the adb pairing service ([PAIRING_TAG]), from whatever process, or one
 * that tells of a pairing code ([tellsOfPairingCode]) is never kept: the code lets a computer pair
 * with the phone. Lines that are not log lines are not kept.
 */
internal fun appLogLines(
    log: String,
    pids: Set<Int>,
): List<String> {
    val lines = log.lines()
    val own = (pids + lines.mapNotNull(::crashedProcess)).toMutableSet()
    return lines.filter { line ->
        val match = LOG_LINE.find(line)
        val pid = match?.groupValues?.get(1)?.toIntOrNull()
        val tag = match?.groupValues?.get(2)
        val message = match?.let { line.substring(it.range.last + 1) }.orEmpty()
        startedProcess(tag, message)?.let { own += it }
        match != null &&
            (pid in own || namesApp(tag, message, own)) &&
            tag != PAIRING_TAG &&
            !tellsOfPairingCode(line)
    }
}

/**
 * The process of this app whose crash [line] is: `Process: dev.phoneagent, PID: <n>` from
 * [CRASH_TAG], for this app's package or a process of it (`dev.phoneagent:<name>`), written by that
 * process <n> itself, as a crash is; `null` for any other line.
 */
private fun crashedProcess(line: String): Int? {
    val match = LOG_LINE.find(line)?.takeIf { it.groupValues[2] == CRASH_TAG } ?: return null
    val writer = match.groupValues[1].toIntOrNull()
    return CRASHED
        .find(line.substring(match.range.last + 1))
        ?.groupValues
        ?.get(1)
        ?.toIntOrNull()
        ?.takeIf { it == writer }
}

/**
 * The process of this app a [START_TAG] [message] says the system started: `Start proc
 * <n>:dev.phoneagent/`, for this app's package or a process of it; `null` for any other.
 */
private fun startedProcess(
    tag: String?,
    message: String,
): Int? =
    STARTED
        .takeIf { tag == START_TAG }
        ?.find(message)
        ?.groupValues
        ?.get(1)
        ?.toIntOrNull()

/** Whether [text] tells of a pairing code, in any case: `pairing code`, `pairing_code`, `PairCode`. */
internal fun tellsOfPairingCode(text: String): Boolean = PAIRING_CODE.containsMatchIn(text)

/**
 * Whether [message], of a [PID_FIELDS] [tag], names this app's package, or a process in [pids] in a
 * field that tag writes a process id in; a number anywhere else (a uid, a caller's pid, an adj) is
 * not taken for one.
 */
private fun namesApp(
    tag: String?,
    message: String,
    pids: Set<Int>,
): Boolean {
    val fields = PID_FIELDS[tag] ?: return false
    return OWN_APP.containsMatchIn(message) ||
        fields.any { field -> field.findAll(message).any { it.groupValues[1].toIntOrNull() in pids } }
}

/** A `threadtime` line: date, time, then its pid (group 1), tid, level and tag (group 2). */
private val LOG_LINE =
    Regex("""^[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} +([0-9]+) +[0-9]+ [VDIWEFA] ([^:]*?) *: """)

/** `PID: <n>`: a crash's `Process: <package>, PID: <n>`, an ANR's `PID: <n>`. */
private val PID_COLON = Regex("""(?<![A-Za-z])PID: ([0-9]+)""")

/** `pid=<n>`, not as the end of a longer name: `ppid=`, `caller_pid=`, `app2pid=`. */
private val PID_EQUALS = Regex("""(?<![A-Za-z0-9_])pid=([0-9]+)""")

/** `(pid <n>)`: `Process <package> (pid <n>) has died`. */
private val PID_IN_PARENS = Regex("""\(pid ([0-9]+)\)""")

/** A process started, killed or exited, its id first: `Start proc <n>:`, `Killing <n>:`, `Process <n> exited`. */
private val PID_FIRST = Regex("""^(?:Start proc|Killing|Process) ([0-9]+)(?::| exited)""")

/**
 * System tags that tell of this app's process (a crash, an app killed or not responding, an
 * activity), and the fields each writes a process id in.
 */
private val PID_FIELDS: Map<String, List<Regex>> =
    mapOf(
        "AndroidRuntime" to listOf(PID_COLON),
        "ActivityManager" to listOf(PID_COLON, PID_EQUALS, PID_IN_PARENS, PID_FIRST),
        "ActivityTaskManager" to listOf(PID_EQUALS, PID_IN_PARENS),
    )

/** The tag a process's crash is written with, by the process itself. */
private const val CRASH_TAG = "AndroidRuntime"

/** A crash of this app's process, or of a process of it (`dev.phoneagent:helper`): its id in group 1. */
private val CRASHED = Regex("""^Process: dev\.phoneagent(?::[A-Za-z0-9_.]+)?, PID: ([0-9]+)""")

/** The tag the system tells of a process it started with. */
private const val START_TAG = "ActivityManager"

/** A start of this app's process, or of a process of it: its id in group 1. */
private val STARTED = Regex("""^Start proc ([0-9]+):dev\.phoneagent(?::[A-Za-z0-9_.]+)?/""")

/** The adb pairing service's tag: its lines tell pairing codes. */
private const val PAIRING_TAG = "AdbDebuggingManager"

/** Text that tells of a pairing code, in any case. */
private val PAIRING_CODE = Regex("pair(?:ing)?[ _-]?code", RegexOption.IGNORE_CASE)

/**
 * This app's package, not as part of a longer name: `dev.phoneagent/.Main`, `dev.phoneagent,`,
 * `dev.phoneagent:helper`, `dev.phoneagent.` at a sentence's end; never `dev.phoneagent.sample`.
 */
private val OWN_APP = Regex("""(?<![A-Za-z0-9_.])dev\.phoneagent(?![A-Za-z0-9_]|\.[A-Za-z0-9_])""")

/** Whether the device [adb] reaches is an emulator. */
internal fun isEmulator(adb: Adb): Boolean = EMULATOR_PROPERTIES.any { propertyValue(adb.text(Getprop(it))) == "1" }

/** Properties that are `1` on an emulator: the boot one on recent images, the kernel one on older. */
private val EMULATOR_PROPERTIES = listOf("ro.boot.qemu", "ro.kernel.qemu")
