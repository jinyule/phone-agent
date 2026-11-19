package dev.phoneagent.eval.harness

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The permissions of what the judge writes into a run directory on disk: a new result gets what the
 * process's umask leaves of `rw-rw-rw-`, as a file written the plain way would, and a result written
 * over an earlier one keeps that one's permissions. Only a POSIX file system has these permissions.
 */
class ResultModeTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun newResultsGetWhatTheUmaskLeaves() {
        assumeTrue(POSIX, "permissions are POSIX file attributes")
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        // What the umask leaves of rw-rw-rw-: a file asked for with those, as a plain write asks.
        val plain = Files.createFile(root.resolve("plain"), PosixFilePermissions.asFileAttribute(ANYONE_RW))
        val umasked = modeOf(plain)
        Files.delete(plain)
        judge.judge(root)
        assertEquals(
            listOf(
                dir.resolve(JUDGMENT),
                root.resolve(SUMMARY_JSON),
                root.resolve(SUMMARY_MD),
            ).associateWith { umasked },
            listOf(dir.resolve(JUDGMENT), root.resolve(SUMMARY_JSON), root.resolve(SUMMARY_MD)).associateWith(::modeOf),
        )
    }

    @Test
    fun aResultWrittenOverAnotherKeepsItsPermissions() {
        assumeTrue(POSIX, "permissions are POSIX file attributes")
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        val earlier = mapOf(dir.resolve(JUDGMENT) to "rw-r-----", root.resolve(SUMMARY_MD) to "rw-------")
        for ((file, mode) in earlier) {
            Files.writeString(file, "earlier")
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode))
        }
        judge.judge(root)
        assertEquals(earlier, earlier.keys.associateWith(::modeOf))
        assertEquals(false, Files.readString(dir.resolve(JUDGMENT)) == "earlier")
    }

    @Test
    fun aReadOnlyResultIsWrittenOverAndStaysReadOnly() {
        assumeTrue(POSIX, "permissions are POSIX file attributes")
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        // A run directory archived read-only, or copied from one, and judged again.
        val earlier =
            mapOf(
                dir.resolve(JUDGMENT) to "r--r--r--",
                root.resolve(SUMMARY_JSON) to "r--------",
                root.resolve(SUMMARY_MD) to "r--r--r--",
            )
        for ((file, mode) in earlier) {
            Files.writeString(file, "earlier")
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode))
        }
        val failure = runCatching { judge.judge(root) }.exceptionOrNull()
        assertEquals(
            null to earlier.mapValues { (_, mode) -> "$mode, written over" },
            failure?.message to
                earlier.mapValues { (file, _) ->
                    "${modeOf(file)}, ${if (Files.readString(file) == "earlier") "as it was" else "written over"}"
                },
        )
    }

    @Test
    fun aResultThatCannotBeWrittenNamesItsFileAndWhy() {
        assumeTrue(POSIX, "permissions are POSIX file attributes")
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val failure = runCatching { judge.judge(root) }.exceptionOrNull()
            assertEquals(
                "cannot write ${dir.resolve(JUDGMENT)}: java.nio.file.AccessDeniedException",
                // The exception's own message is the path it failed on.
                failure?.message?.substringBefore(": /"),
            )
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    private fun modeOf(file: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(file))
}

private val POSIX = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
private val ANYONE_RW = PosixFilePermissions.fromString("rw-rw-rw-")
