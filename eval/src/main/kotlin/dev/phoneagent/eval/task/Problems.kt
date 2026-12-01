package dev.phoneagent.eval.task

/** Problems found in one file, each at the line of its node ([Decoded.problemAt]). */
internal class Problems(
    private val decoded: Decoded<*>,
) {
    /** The problems so far, in the order they were found. */
    val list: MutableList<EvalFileException> = mutableListOf()

    /** Notes [problem] at the JSON [path] unless [holds]. */
    fun expect(
        holds: Boolean,
        path: String,
        problem: () -> String,
    ) {
        if (!holds) list += decoded.problemAt(path, problem())
    }

    /** The single choice of a step or check written at [path], or `null` after noting the problem. */
    fun <T> one(
        chosen: List<T>,
        keys: List<String>,
        path: String,
    ): T? {
        expect(chosen.size == 1, path) { "needs exactly one of ${keys.joinToString()}, has ${chosen.size}" }
        return chosen.singleOrNull()
    }
}

/** [key] in [ns] is a tracked setting ([TRACKED_SETTINGS]). */
internal fun Problems.setting(
    ns: Namespace,
    key: String,
    path: String,
): Unit = expect(SettingKey(ns, key) in TRACKED_SETTINGS, "$path.key") { "'${ns.wire}/$key' is not a tracked setting" }

/** [name] is a test contact's ([isContactName]); [email], when given, a test address. */
internal fun Problems.contact(
    name: String,
    email: String?,
    path: String,
) {
    expect(isContactName(name), "$path.name") { "'$name' is not a test contact ($TEST_PREFIX + $NAME_TAIL)" }
    expect(
        email == null || TEST_ADDRESS.matches(email),
        "$path.email",
    ) { "'$email' is not a test address ($TEST_ADDRESS)" }
}

/** [name] is a plain file name ([isFileName]). */
internal fun Problems.file(
    name: String,
    path: String,
): Unit = expect(isFileName(name), path) { "'$name' is not a file name ($FILE_NAME, no ..)" }

/** [hour] and [minute] are a time of day. */
internal fun Problems.alarm(
    hour: Int,
    minute: Int,
    path: String,
) {
    expect(hour in HOURS, "$path.hour") { "$hour is not in $HOURS" }
    expect(minute in MINUTES, "$path.minute") { "$minute is not in $MINUTES" }
}

/** [role] is one of [task]'s apps. */
internal fun Problems.role(
    task: Task,
    role: String,
    path: String,
): Unit = expect(role in task.apps, path) { "'$role' is not one of the task's apps ${task.apps}" }

/** [text] is short text: 1 to [TEXT_MAX] characters, no control characters, no surrounding space. */
internal fun Problems.text(
    text: String,
    path: String,
): Unit =
    expect(TEXT.matches(text), path) {
        "must be 1 to $TEXT_MAX characters, no control characters or surrounding space"
    }

/** Whether [name] is a test contact's name: [TEST_PREFIX], then letters, digits and dashes. */
internal fun isContactName(name: String): Boolean =
    name.startsWith(TEST_PREFIX) && NAME_TAIL.matches(name.removePrefix(TEST_PREFIX))

/** Whether [name] is a plain file name: no directory, not hidden, no `..`. */
internal fun isFileName(name: String): Boolean = FILE_NAME.matches(name) && ".." !in name

/** Hours of a day. */
internal val HOURS: IntRange = 0..23

/** Minutes of an hour. */
internal val MINUTES: IntRange = 0..59

private val NAME_TAIL = Regex("[\\p{L}\\p{N}-]{1,32}")

/** A test contact's address: example.com is reserved and delivers to nobody. */
internal val TEST_ADDRESS: Regex = Regex("[a-z0-9._-]{1,32}@example\\.com")
private val FILE_NAME = Regex("[\\p{L}\\p{N}_-][\\p{L}\\p{N}._-]{0,63}")
private const val TEXT_MAX = 200
private val TEXT = Regex("\\S(?:[^\\p{Cntrl}]{0,${TEXT_MAX - 2}}\\S)?")
