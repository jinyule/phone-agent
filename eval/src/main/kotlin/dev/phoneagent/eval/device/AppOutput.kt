package dev.phoneagent.eval.device

import dev.phoneagent.core.ids.SessionId

/**
 * The packages `pm list packages` printed, one `package:<name>` line each; any other line is an
 * [AdbException].
 */
internal fun installedPackages(output: String): Set<String> =
    withoutNewline(output)
        .lines()
        .filter { it.isNotEmpty() }
        .mapTo(mutableSetOf()) { line ->
            if (!line.startsWith(PACKAGE_LINE)) unreadable("pm list packages printed a line that names no package")
            line.removePrefix(PACKAGE_LINE)
        }

/**
 * The one APK `pm path` printed for this app, as a `package:<path>` line whose path is an installed
 * APK's ([isInstalledApk]); none, more than one (a split install, which the harness never makes), a
 * path of another shape, or any other line is an [AdbException].
 */
internal fun installedApk(output: String): String {
    val lines = withoutNewline(output).lines().filter { it.isNotEmpty() }
    val line = lines.singleOrNull() ?: unreadable("pm path printed ${lines.size} lines for this app, not one")
    if (!line.startsWith(PACKAGE_LINE)) unreadable("pm path printed a line that names no APK")
    return line.removePrefix(PACKAGE_LINE).takeIf(::isInstalledApk)
        ?: unreadable("pm path printed a path that is not an installed APK's")
}

/**
 * The SHA-256 `sha256sum` printed, in lower-case hex: the first word of its line; anything else is an
 * [AdbException].
 */
internal fun sha256Sum(output: String): String =
    withoutNewline(output).substringBefore(' ').takeIf { SHA256.matches(it) }
        ?: unreadable("sha256sum printed no SHA-256")

/**
 * This app's accessibility service as `dumpsys accessibility` lists it, in the first user's
 * `Bound services:{…}` and `Crashed services:{…}` lines: by its label or its class name. Output
 * without both lines is an [AdbException].
 */
internal fun serviceState(output: String): ServiceState {
    val lines = output.lines().map(String::trim)

    fun listed(heading: String): Boolean {
        val line =
            lines.firstOrNull { it.startsWith(heading) } ?: unreadable("dumpsys accessibility printed no '$heading'")
        return SERVICE_NAMES.any { it in line }
    }
    return ServiceState(bound = listed(BOUND), crashed = listed(CRASHED_LIST))
}

/** Whether this app's accessibility service is bound, and whether it is listed as crashed. */
internal data class ServiceState(
    val bound: Boolean,
    val crashed: Boolean,
)

/**
 * The names `ls -1` printed for the app's [dir] ([RunAsLs]): none when the app has not made it yet,
 * as `ls` says on stderr. Any other failure is an [AdbException].
 */
internal fun appDirNames(
    output: AdbOutput,
    dir: AppDir,
): Set<String> =
    when {
        output.exitCode == 0 -> withoutNewline(output.text).lines().filter { it.isNotEmpty() }.toSet()
        NO_SUCH_FILE in output.stderr -> emptySet()
        else -> unreadable("ls of files/${dir.path} exited ${output.exitCode}: ${output.error}")
    }

/**
 * The session directories [RunAsLs] of [AppDir.SESSIONS] printed ([appDirNames]); a name that is no
 * session id is an [AdbException].
 */
internal fun sessionIds(output: AdbOutput): Set<SessionId> =
    appDirNames(output, AppDir.SESSIONS).mapTo(mutableSetOf()) { name ->
        if (!SESSION_NAME.matches(name)) unreadable("files/sessions holds an entry that is no session id")
        SessionId(name)
    }

/**
 * The values `content call` printed as one line `Result: Bundle[{<key>=<value>, …}]`, by key: each
 * key a lowercase word, each value letters, digits and `_`. Any other output, or a key named twice,
 * is an [AdbException] about [what] that quotes none of it.
 */
internal fun bundleValues(
    output: String,
    what: String,
): Map<String, String> {
    val inner =
        BUNDLE.matchEntire(withoutNewline(output))?.groupValues?.get(1)
            ?: unreadable("content call of $what printed no bundle")
    val pairs =
        if (inner.isEmpty()) {
            emptyList()
        } else {
            inner.split(", ").map {
                BUNDLE_VALUE.matchEntire(it) ?: unreadable("content call of $what printed a value it cannot read")
            }
        }
    val values = pairs.associate { it.groupValues[1] to it.groupValues[2] }
    if (values.size != pairs.size) unreadable("content call of $what printed a key twice")
    return values
}

private fun withoutNewline(output: String): String = output.removeSuffix("\n").removeSuffix("\r")

private fun unreadable(problem: String): Nothing = throw AdbException(problem)

private const val PACKAGE_LINE = "package:"
private val SHA256 = Regex("[0-9a-f]{64}")
private const val NO_SUCH_FILE = "No such file or directory"
private const val BOUND = "Bound services:{"
private const val CRASHED_LIST = "Crashed services:{"
private val SESSION_NAME = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*")
private val BUNDLE = Regex("Result: Bundle\\[\\{(.*)\\}\\]")
private val BUNDLE_VALUE = Regex("([a-z_]+)=([A-Za-z0-9_]+)")

// The service's label starts with the app's name in every language; the class name stands in
// while the label is not loaded.
private val SERVICE_NAMES = listOf("PhoneAgent", "AgentAccessibilityService")
