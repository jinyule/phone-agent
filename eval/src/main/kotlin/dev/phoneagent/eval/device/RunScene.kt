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
 * The lines of [log] (`logcat -v threadtime`) from a process of this app, or of a [PID_FIELDS] tag
 * whose message names this app's package or a process of this app where that tag writes one
 * ([namesApp]), in order: a system tag's line about another app is not kept. This app's processes
 * are [pids], those running now, and those [log] tells were this app's ([ownProcess]), so the lines
 * of one that crashed and is gone are kept too. A line of the adb pairing service ([PAIRING_TAG]),
 * from whatever process, or one that tells of a pairing code ([tellsOfPairingCode]) is never kept:
 * the code lets a computer pair with the phone. Lines that are not log lines are not kept.
 */
internal fun appLogLines(
    log: String,
    pids: Set<Int>,
): List<String> {
    val lines = log.lines()
    val own = pids + lines.mapNotNull(::ownProcess)
    return lines.filter { line ->
        val match = LOG_LINE.find(line)
        val pid = match?.groupValues?.get(1)?.toIntOrNull()
        val tag = match?.groupValues?.get(2)
        match != null &&
            (pid in own || namesApp(tag, line.substring(match.range.last + 1), own)) &&
            tag != PAIRING_TAG &&
            !tellsOfPairingCode(line)
    }
}

/**
 * The process of this app [line] tells of as its own: a crash's `Process: dev.phoneagent, PID: <n>`
 * (`AndroidRuntime`), a start's `Start proc <n>:dev.phoneagent/` (`ActivityManager`), each for this
 * app's package or a process of it (`dev.phoneagent:<name>`); `null` for any other line.
 */
private fun ownProcess(line: String): Int? {
    val match = LOG_LINE.find(line) ?: return null
    return OWN_PROCESS[match.groupValues[2]]
        ?.find(line.substring(match.range.last + 1))
        ?.groupValues
        ?.get(1)
        ?.toIntOrNull()
}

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

/**
 * System tags that tell of a process of this app as its own, and how (the process id in group 1):
 * this app's package as the process's name, or a process of it (`dev.phoneagent:helper`).
 */
private val OWN_PROCESS: Map<String, Regex> =
    mapOf(
        "AndroidRuntime" to Regex("""^Process: dev\.phoneagent(?::[A-Za-z0-9_.]+)?, PID: ([0-9]+)"""),
        "ActivityManager" to Regex("""^Start proc ([0-9]+):dev\.phoneagent(?::[A-Za-z0-9_.]+)?/"""),
    )

/** The adb pairing service's tag: its lines tell pairing codes. */
private const val PAIRING_TAG = "AdbDebuggingManager"

/** Text that tells of a pairing code, in any case. */
private val PAIRING_CODE = Regex("pair(?:ing)?[ _-]?code", RegexOption.IGNORE_CASE)

/**
 * This app's package, not as part of a longer name: `dev.phoneagent/.Main`, `dev.phoneagent,`,
 * `dev.phoneagent:helper`, `dev.phoneagent.` at a sentence's end; never `dev.phoneagent.sample`.
 */
private val OWN_APP = Regex("""(?<![A-Za-z0-9_.])dev\.phoneagent(?![A-Za-z0-9_]|\.[A-Za-z0-9_])""")

/** Properties that are `1` on an emulator: the boot one on recent images, the kernel one on older. */
private val EMULATOR_PROPERTIES = listOf("ro.boot.qemu", "ro.kernel.qemu")
