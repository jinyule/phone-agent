package dev.phoneagent.eval.task

import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer

/**
 * A device the task set runs on, `eval/devices/<id>.yaml` (design §2.1): what the probe checks
 * ([sdk], [locale]) and the package of each role tasks name ([apps]).
 *
 * @property parts per role, the other packages whose pages open inside its app's own task, as the
 *   settings app's search does: a force-stop of the app leaves them there for the next task to find.
 * @property launcher the home app's package, for the focus checks.
 */
@Serializable
internal data class DeviceProfile(
    val id: String,
    val sdk: Int,
    val locale: String,
    val apps: Map<String, String>,
    val launcher: String,
    val parts: Map<String, List<String>> = emptyMap(),
) {
    /** The package of [role], which a loaded task only names when the profile has it. */
    fun packageOf(role: String): String = apps.getValue(role)

    /** The problems of this profile, decoded as [decoded] from [fileName] (`<id>.yaml`). */
    fun problems(
        decoded: Decoded<DeviceProfile>,
        fileName: String,
    ): List<EvalFileException> {
        val found = mutableListOf<EvalFileException>()

        fun at(
            path: String,
            problem: String,
        ) {
            found += decoded.problemAt(path, problem)
        }
        if (!PROFILE_ID.matches(id)) at("$.id", "'$id' is not a profile id ($PROFILE_ID)")
        if (fileName != "$id.yaml") at("$.id", "'$id' differs from the file name $fileName")
        if (sdk !in SDK) at("$.sdk", "$sdk is not in $SDK")
        if (!LOCALE.matches(locale)) at("$.locale", "'$locale' is not a locale ($LOCALE)")
        if (apps.isEmpty()) at("$.apps", "needs at least one role")
        for ((role, pkg) in apps) {
            if (!ROLE_NAME.matches(role)) at("$.apps.$role", "'$role' is not a role ($ROLE_NAME)")
            packageName(pkg)?.let { at("$.apps.$role", it) }
        }
        if (apps.values.distinct().size != apps.size) at("$.apps", "two roles have the same package")
        packageName(launcher)?.let { at("$.launcher", it) }
        partProblems(::at)
        return found
    }

    private fun partProblems(at: (path: String, problem: String) -> Unit) {
        for ((role, packages) in parts) {
            if (role !in apps) at("$.parts.$role", "'$role' is not a role of this profile")
            packages.forEachIndexed { i, pkg -> packageName(pkg)?.let { at("$.parts.$role[$i]", it) } }
        }
    }

    companion object {
        /** The profile in [text], read from [source] whose file name is [fileName]. */
        fun load(
            source: String,
            fileName: String,
            text: String,
        ): DeviceProfile {
            val decoded = decodeOrThrow(source, text, serializer<DeviceProfile>())
            val problems = decoded.value.problems(decoded, fileName)
            if (problems.isNotEmpty()) throw InvalidEvalFilesException(problems)
            return decoded.value
        }
    }
}

/** Why [pkg] cannot be a role's package, or `null`: it must be a package name, and never this app's. */
private fun packageName(pkg: String): String? =
    when {
        !isPackageName(pkg) -> "'$pkg' is not a package name"
        isOwnPackage(pkg) -> "'$pkg' is this app; tasks never drive it"
        else -> null
    }

/** Whether [pkg] is this app's, or one of its test APKs (`dev.phoneagent.test`). */
internal fun isOwnPackage(pkg: String): Boolean = pkg == OWN_PACKAGE || pkg.startsWith("$OWN_PACKAGE.")

/** The app's own package: eval never sets it up, clears it or names it as a task's app. */
internal const val OWN_PACKAGE: String = "dev.phoneagent"

/** What a device profile's id may be; its file is `<id>.yaml`. */
internal val PROFILE_ID: Regex = Regex("[a-z0-9-]{3,64}")
private val ROLE_NAME = Regex("[a-z]{2,32}")
private val SDK = 30..40
private val LOCALE = Regex("[a-z]{2}-[A-Z]{2}")

/**
 * Whether [pkg] is an Android package name: at most [MAX_PACKAGE_LENGTH] characters, 2 to
 * [MAX_PACKAGE_SEGMENTS] dot-separated segments, each a letter then letters, digits and underscores.
 * The length is checked before anything else reads the value, so no regex runs over a long one.
 */
internal fun isPackageName(pkg: String): Boolean {
    if (pkg.length > MAX_PACKAGE_LENGTH) return false
    val segments = pkg.split('.')
    return segments.size in 2..MAX_PACKAGE_SEGMENTS && segments.all(PACKAGE_SEGMENT::matches)
}

private const val MAX_PACKAGE_LENGTH = 255
private const val MAX_PACKAGE_SEGMENTS = 16
private val PACKAGE_SEGMENT = Regex("[a-zA-Z][a-zA-Z0-9_]*")
