package dev.phoneagent.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Fails when a regex in [sources] uses a construct Android reads differently ([RegexPortability])
 * and [exceptions] does not allow it, when an entry of [exceptions] allows nothing, or when the
 * [canary] no longer reports every construct that [expected] lists, which must be all of them, or
 * has a line that reports nothing ([RegexPortability.canaryProblem]).
 */
@CacheableTask
abstract class VerifyRegexPortabilityTask : DefaultTask() {
    /** Kotlin sources under [root]. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** The repository root; findings and `exceptions.txt` name files by their path relative to it. */
    @get:Internal
    abstract val root: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val exceptions: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val canary: RegularFileProperty

    /** Declarations [canary] imports from another file; its own lines need not report anything. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val canarySupport: RegularFileProperty

    /** One construct per line; blank lines and `#` comments are ignored. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val expected: RegularFileProperty

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun verify() {
        verifyCanary()
        val base = root.get().asFile
        val files = sources.files.sorted().associate { it.relativeTo(base).invariantSeparatorsPath to it.readText() }
        val allowed =
            try {
                RegexPortability.parseAllowances(exceptions.get().asFile.readText())
            } catch (e: IllegalArgumentException) {
                throw GradleException(e.message ?: "invalid exceptions.txt", e)
            }
        val result = RegexPortability.check(files, allowed)
        val problems =
            result.findings.map { it.toString() } +
                result.unused.map { "exceptions.txt allows `${it.construct}` in ${it.file}, which no regex there uses" }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "regexes that Android reads differently (engineering-baseline §2):\n" +
                    problems.joinToString("\n") { "  $it" } +
                    "\nWrite the platform-independent form, or allow it in config/regex-portability/exceptions.txt " +
                    "with the reason the file needs it.",
            )
        }
        marker.get().asFile.writeText("${result.sites} regexes in ${files.size} files, ${allowed.size} allowed\n")
    }

    /** The canary must report every construct, and [expected] must list exactly all of them. */
    private fun verifyCanary() {
        val listed =
            expected
                .get()
                .asFile
                .readLines()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        RegexPortability
            .canaryProblem(canary.get().asFile.readText(), listed, canarySupport.get().asFile.readText())
            ?.let { throw GradleException(it) }
    }
}
