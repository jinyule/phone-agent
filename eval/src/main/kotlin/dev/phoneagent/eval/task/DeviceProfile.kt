package dev.phoneagent.eval.task

import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer

/**
 * A device the task set runs on, `eval/devices/<id>.yaml` (design §2.1): what the probe checks
 * ([sdk], [locale]) and the package of each role tasks name ([apps]).
 *
 * @property launcher the home app's package, for the focus checks.
 */
@Serializable
internal data class DeviceProfile(
    val id: String,
    val sdk: Int,
    val locale: String,
    val apps: Map<String, String>,
    val launcher: String,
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
        return found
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
        !PACKAGE_NAME.matches(pkg) -> "'$pkg' is not a package name"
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

/** What an Android package name may be. */
internal val PACKAGE_NAME: Regex = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")
