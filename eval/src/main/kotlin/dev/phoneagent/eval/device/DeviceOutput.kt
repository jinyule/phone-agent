package dev.phoneagent.eval.device

import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.task.EVAL_FILES_DIR

/** `settings get`'s output as a value: `null` when it printed `null`, the setting being unset. */
internal fun settingValue(output: String): String? = withoutNewline(output).takeUnless { it == "null" }

/**
 * `getprop`'s output as a value: `null` when it printed an empty line, the property being unset, or
 * only spaces, which no answer can show either (a snapshot never holds a blank value).
 */
internal fun propertyValue(output: String): String? = withoutNewline(output).takeUnless { it.isBlank() }

/**
 * The rows `content query` printed for [projection]: `Row: <n> <column>=<value>, …` in projection
 * order, `NULL` for a null value, `No result found.` for none. A value runs up to the next column's
 * `, <column>=`, so a comma inside it does not end it; a line that starts no row continues the last
 * value. Anything else is an [AdbException].
 */
internal fun contentRows(
    output: String,
    projection: List<Column>,
): List<Map<Column, String?>> {
    if (output.trim() == NO_RESULT) return emptyList()
    val rows = mutableListOf<StringBuilder>()
    for (line in withoutNewline(output).lines()) {
        val start = ROW_START.matchAt(line, 0)
        if (start != null) {
            rows += StringBuilder(line.substring(start.range.last + 1))
        } else {
            val last = rows.lastOrNull() ?: unreadable("content query printed '$line' before a row")
            last.append('\n').append(line)
        }
    }
    return rows.map { row(it.toString(), projection) }
}

private fun row(
    text: String,
    projection: List<Column>,
): Map<Column, String?> {
    val values = linkedMapOf<Column, String?>()
    var rest = text
    projection.forEachIndexed { index, column ->
        val key = (if (index == 0) "" else ", ") + column.text + "="
        if (!rest.startsWith(key)) unreadable("content query row '$text' has no ${column.text} where expected")
        rest = rest.substring(key.length)
        val end = projection.getOrNull(index + 1)?.let { next -> rest.indexOf(", ${next.text}=") } ?: rest.length
        if (end < 0) unreadable("content query row '$text' lacks a column after ${column.text}")
        values[column] = rest.substring(0, end).takeUnless { it == NULL_VALUE }
        rest = rest.substring(end)
    }
    return values
}

/**
 * The names `ls` printed for [EVAL_FILES_DIR] ([Ls]): none when the directory does not exist yet.
 * Any other failure is an [AdbException].
 */
internal fun fileNames(output: AdbOutput): Set<String> =
    when {
        output.exitCode == 0 -> withoutNewline(output.text).lines().filter { it.isNotEmpty() }.toSet()
        NO_SUCH_FILE in output.stderr -> emptySet()
        else -> unreadable("ls $EVAL_FILES_DIR exited ${output.exitCode}: ${output.error}")
    }

/**
 * The alarm clocks `dumpsys alarm` lists, in the device's local time: each `Alarm{<id> …}` with a
 * `triggerTime=<yyyy-MM-dd HH:mm:ss…>` line under it, once. The dump writes an alarm that is also
 * the next wake from idle a second time, with the same id.
 */
internal fun alarmTimes(output: String): List<AlarmTime> {
    val times = linkedMapOf<String, AlarmTime>()
    var alarm = ""
    for (line in output.lineSequence()) {
        ALARM_ID.find(line)?.let { alarm = it.groupValues[1] }
        TRIGGER_TIME.matchAt(line, 0)?.let {
            times[alarm] = AlarmTime(it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }
    }
    return times.values.toList()
}

/** The package of the window that `dumpsys window` says has the focus (`mCurrentFocus`), or `null`. */
internal fun focusedPackage(output: String): String? = CURRENT_FOCUS.find(output)?.let { it.groupValues[1] }

/**
 * How [ContentCallAnswer] went, from what `content call` printed: one line
 * `Result: Bundle[{outcome=<outcome>}]`. Anything else is an [AdbException].
 */
internal fun answerOutcome(output: String): AnswerOutcome {
    val line = withoutNewline(output)
    val wire = ANSWER_RESULT.matchEntire(line)?.groupValues?.get(1)
    return AnswerOutcome.entries.firstOrNull { it.wire == wire }
        ?: unreadable("content call of answer printed no outcome the harness knows")
}

/** How the debug task provider took an answer. */
internal enum class AnswerOutcome(
    val wire: String,
) {
    /** The app's task took the reply. */
    ANSWERED("answered"),

    /** The prompt takes no reply now, or the app has no task. */
    CLOSED("closed"),

    /** The provider could not read the request; nothing was answered. */
    BROKEN("broken"),
}

private fun withoutNewline(output: String): String = output.removeSuffix("\n").removeSuffix("\r")

private fun unreadable(problem: String): Nothing = throw AdbException(problem)

private const val NO_RESULT = "No result found."
private const val NULL_VALUE = "NULL"
private const val NO_SUCH_FILE = "No such file or directory"
private val ROW_START = Regex("Row: [0-9]+ ")
private val ANSWER_RESULT = Regex("Result: Bundle\\[\\{outcome=([a-z]+)\\}\\]")
private val ALARM_ID = Regex("Alarm\\{([0-9a-f]+) ")
private val TRIGGER_TIME = Regex("\\s*triggerTime=[0-9]{4}-[0-9]{2}-[0-9]{2} ([0-9]{2}):([0-9]{2}):")
private val CURRENT_FOCUS = Regex("mCurrentFocus=Window\\{\\S+ u[0-9]+ ([^\\s/}]+)")

/**
 * The ports [ReverseList] or [ForwardList] prints as mapped: each line is `<device> <from> <to>`,
 * and `<from>` (the device's port of a reverse, the computer's of a forward) is the one a batch
 * maps; only `tcp:<port>` counts.
 */
internal fun mappedPorts(output: String): Set<Int> =
    output
        .lineSequence()
        .mapNotNull { line ->
            val from = line.split(' ', '\t').filter { it.isNotEmpty() }.getOrNull(1)
            from?.takeIf { it.startsWith(TCP) }?.removePrefix(TCP)?.toIntOrNull()
        }.toSet()

private const val TCP = "tcp:"
