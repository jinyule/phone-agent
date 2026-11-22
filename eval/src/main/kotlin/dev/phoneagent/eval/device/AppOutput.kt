package dev.phoneagent.eval.device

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

private fun withoutNewline(output: String): String = output.removeSuffix("\n").removeSuffix("\r")

private fun unreadable(problem: String): Nothing = throw AdbException(problem)

private const val PACKAGE_LINE = "package:"
private const val BOUND = "Bound services:{"
private const val CRASHED_LIST = "Crashed services:{"

// The service's label starts with the app's name in every language; the class name stands in
// while the label is not loaded.
private val SERVICE_NAMES = listOf("PhoneAgent", "AgentAccessibilityService")
