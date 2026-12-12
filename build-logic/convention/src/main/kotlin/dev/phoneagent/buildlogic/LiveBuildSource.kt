package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import javax.inject.Inject

/**
 * What git says about the build a live import ran, for the test JVM to judge (`LiveBuild` in
 * `:core`'s tests): `<commit> <changes> <owners>`, where `<commit>` is the full commit `live.json`
 * names, `<changes>` how many files under `src/main` of [Parameters.project] differ between it and
 * the working tree (changed since, committed or not, or new and not ignored), and `<owners>` how
 * many of the files the app's own packages and labels come from ([OWNERS]) differ the same way,
 * or [UNKNOWN] when one of those names no file in the working tree (moved, say: what the phone
 * judged with is then not compared); both [UNKNOWN] when it is not a commit of this clone: git
 * resolves it to no commit, or to a commit that is not itself (a tag of that name, or a tag
 * object). `null`, and git is not run,
 * when `live.json` is not a regular file in a directory, either of them a link (nothing is read
 * through one), cannot be read, or has no line [COMMIT_LINE] matches exactly once: the import then
 * refuses the link or the file it cannot read, each by its place and never by its path, or refuses
 * for want of a check, or for the commit itself.
 *
 * Only that line of `live.json` is read, as `LiveManifest.encode` writes it; the test JVM decodes
 * the whole file and refuses unless the commit it names is the one checked here. A value that is
 * not a full commit never reaches git's command line. Fails with [GradleException] when git
 * fails on a commit it has.
 */
abstract class LiveBuildSource : ValueSource<String, LiveBuildSource.Parameters> {
    /** Where `live.json` is, and the project whose `src/main` is compared. */
    interface Parameters : ValueSourceParameters {
        /** `live.json` of the import. */
        val manifest: RegularFileProperty

        /** The project whose `src/main` is compared (`:core`). */
        val project: DirectoryProperty
    }

    /** Runs git. */
    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): String? {
        val manifest = parameters.manifest.get().asFile
        val path = manifest.toPath()
        if (!Files.isDirectory(path.parent, NOFOLLOW_LINKS) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        val text =
            try {
                manifest.readText()
            } catch (unreadable: IOException) {
                // Its message is the path; the test JVM refuses the file by its place instead.
                return null
            }
        val commit =
            COMMIT_LINE
                .findAll(text)
                .map { it.groupValues[1] }
                .singleOrNull()
                ?: return null
        val project = parameters.project.get().asFile
        val resolved = git(project, "rev-parse", "--verify", "--quiet", "$commit^{commit}")
        val id = resolved.text.trim()
        // Only the commit's own full ID passes; what is compared is the commit git resolved.
        if (resolved.code != 0 || id != commit) return "$commit $UNKNOWN $UNKNOWN"
        val owners = if (OWNERS.all { names(project, it) }) changes(project, id, OWNERS).toString() else UNKNOWN
        return "$commit ${changes(project, id, listOf(MAIN))} $owners"
    }

    /** Whether [pathspec] names a file of the working tree of [project], tracked or not ignored. */
    private fun names(
        project: File,
        pathspec: String,
    ): Boolean {
        val listed = git(project, "ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", pathspec)
        if (listed.code != 0) throw GradleException("git failed with exit code ${listed.code} listing the app's owners")
        return listed.text.isNotEmpty()
    }

    /**
     * How many files [pathspecs] match differ between [commit] and the working tree of [project]:
     * changed since, committed or not, or new and not ignored.
     */
    private fun changes(
        project: File,
        commit: String,
        pathspecs: List<String>,
    ): Int {
        val changed = git(project, "diff", "--name-only", "--no-renames", "-z", commit, "--", *pathspecs.toTypedArray())
        val untracked =
            git(project, "ls-files", "--others", "--exclude-standard", "-z", "--", *pathspecs.toTypedArray())
        for (run in listOf(changed, untracked)) {
            // The commit is not quoted: it is whatever live.json gives, a key too.
            val failure = "git failed with exit code ${run.code} on the live import's commit"
            if (run.code != 0) throw GradleException(failure)
        }
        return (changed.text.split(NUL) + untracked.text.split(NUL)).count { it.isNotEmpty() }
    }

    private class Run(
        val code: Int,
        val text: String,
    )

    private fun git(
        directory: File,
        vararg args: String,
    ): Run {
        val out = ByteArrayOutputStream()
        val result =
            exec.exec {
                commandLine(listOf("git", "-C", directory.path) + args)
                standardOutput = out
                errorOutput = ByteArrayOutputStream()
                isIgnoreExitValue = true
            }
        return Run(result.exitValue, out.toString(Charsets.UTF_8))
    }

    companion object {
        /** The changes and the owners' changes when this clone does not have the commit. */
        const val UNKNOWN: String = "unknown"

        /** The sources compared, relative to the project. */
        private const val MAIN = "src/main"

        /**
         * The files the phone's own packages and labels come from (`productConfig` in `:app`), from
         * the top of the clone: the package (`applicationId`) and whatever else may set or suffix
         * it: the app's build file, the root build and settings scripts, every convention plugin,
         * and the build file of the Android library the app depends on (`:privileged`; a new
         * Android library module's build file has to be added here); every `values*` directory
         * anywhere in the clone, at any depth, in a source set's `res` or in a resource directory a
         * build file adds elsewhere, where the app's names and their translations are and where a
         * library's resources of the same name would win over them; the versions of the dependencies, whose resources merge into the
         * app's too; the code that picks the names and their languages; and the constants `:core`'s
         * tests take for them, which the app's tests pin to that code, in the debug and the release
         * variant. Whole files: a change to any text in them counts. The other modules' build files
         * (`:core`, `:eval`, build-logic's own) are left out: they change often and set nothing of
         * the app's.
         *
         * It holds for an APK built from a clean checkout of a commit the app's tests passed on.
         * Not compared: what an APK built from a working tree with changes was built from, and what
         * git is told not to see (assume-unchanged, skip-worktree, ignored files). Not pinned by the
         * app's tests: names a dependency's AAR defines under a qualifier the pins do not read, and
         * owners given to a task in a way the app's source rule, which counts names, does not see.
         */
        private val OWNERS: List<String> =
            listOf(
                ":(top,literal)app/build.gradle.kts",
                ":(top,literal)build.gradle.kts",
                ":(top,literal)settings.gradle.kts",
                ":(top,glob)build-logic/convention/src/main/**",
                ":(top,literal)privileged/build.gradle.kts",
                ":(top,glob)**/values*/**",
                ":(top,literal)gradle/libs.versions.toml",
                ":(top,literal)app/src/main/kotlin/dev/phoneagent/app/task/AppTasks.kt",
                ":(top,literal)core/src/testFixtures/kotlin/dev/phoneagent/core/testing/ProductOwners.kt",
            )

        /** What `-z` ends each path with. */
        private val NUL = Char(0).toString()

        /**
         * The top-level `commit` field as `LiveManifest.encode` writes it: four spaces in, a full
         * commit (a SHA-1, 40 lowercase hex digits, as `LiveManifest` takes it), an optional comma.
         * A field further in is indented more; a line break in a string is escaped, so no string
         * starts a line.
         */
        val COMMIT_LINE: Regex = Regex("^ {4}\"commit\": \"([0-9a-f]{40})\",?$", RegexOption.MULTILINE)
    }
}
