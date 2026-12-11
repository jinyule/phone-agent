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
 * What git says about the build a live import ran (WP11 design §7.2), for the test JVM to judge
 * (`LiveBuild` in `:core`'s tests): `<commit> <changes>`, where `<commit>` is the full commit
 * `live.json` names and `<changes>` how many files under `src/main` of [Parameters.project] differ
 * between it and the working tree (changed since, committed or not, or new and not ignored), or
 * [UNKNOWN] when it is not a commit of this clone: git resolves it to no commit, or to a commit
 * that is not itself (a tag of that name, or a tag object). `null`, and git is not run, when
 * `live.json` is not a regular file in a directory, either of them a link (nothing is read through
 * one), cannot be read, or has no line [COMMIT_LINE] matches exactly once: the import then refuses
 * the link or the file it cannot read, each by its place and never by its path, or refuses for want
 * of a check, or for the commit itself.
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
        if (resolved.code != 0 || id != commit) return "$commit $UNKNOWN"
        val changed = git(project, "diff", "--name-only", "--no-renames", "-z", id, "--", MAIN)
        val untracked = git(project, "ls-files", "--others", "--exclude-standard", "-z", "--", MAIN)
        for (run in listOf(changed, untracked)) {
            // The commit is not quoted: it is whatever live.json gives, a key too.
            val failure = "git failed with exit code ${run.code} on the live import's commit"
            if (run.code != 0) throw GradleException(failure)
        }
        val files = (changed.text.split(NUL) + untracked.text.split(NUL)).count { it.isNotEmpty() }
        return "$commit $files"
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
        /** The changes when this clone does not have the commit. */
        const val UNKNOWN: String = "unknown"

        /** The sources compared, relative to the project. */
        private const val MAIN = "src/main"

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
