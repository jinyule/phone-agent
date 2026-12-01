package dev.phoneagent.eval.harness

import dev.phoneagent.eval.task.YamlTree
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import com.sun.management.ThreadMXBean as AllocationBean

/**
 * A device profile far over the size limit, judged from the checkout as the harness judges: it is
 * read only as far as a task file is, so failing it allocates a bounded amount whatever its size.
 */
class ProfileCostTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun aProfileOverTheLimitIsReadOnlyAsFarAsTheLimitCanReach() {
        // Codex's a-r4 S4: a profile was read whole, 16 MiB allocating some 34 MB, before its size failed it.
        val devices = Files.createDirectories(root.resolve("devices"))
        val profile = devices.resolve("${MANIFEST_SAMPLE.device}.yaml")
        Files.copy(DEVICES.resolve(profile.fileName), profile)
        val runs = Files.createDirectories(root.resolve("runs"))
        RunDirWriter(runs)
        val judge = OfflineJudge(TASKS, devices, POLICY_RULES)
        // Judged with the real profile and failed with one a byte over the limit, so the classes both need
        // are there before anything is measured.
        judge.judge(runs)
        Files.writeString(profile, "#".repeat(YamlTree.MAX_FILE_BYTES + 1))
        failed(judge, runs)
        val sizes = listOf(1, 4, 16)
        val loads =
            sizes.associateWith { mib ->
                Files.writeString(profile, "#" + "x".repeat(mib * 1024 * 1024 - 1))
                failed(judge, runs)
            }
        val tooLarge = "$profile: the file has more than ${YamlTree.MAX_CODE_POINTS} code points"
        assertEquals(
            sizes.associateWith { tooLarge to true },
            loads.mapValues { (_, load) -> load.first to (load.second < OVERSIZED_PROFILE_BOUND) },
            "allocated: ${loads.mapValues { it.value.second }}",
        )
    }

    /** The message [judge] fails [runs] with, and the bytes judging allocated. */
    private fun failed(
        judge: OfflineJudge,
        runs: Path,
    ): Pair<String, Long> {
        val bean = ManagementFactory.getThreadMXBean() as AllocationBean
        val before = bean.currentThreadAllocatedBytes
        val failure = assertThrows<HarnessException> { judge.judge(runs) }
        return failure.message.orEmpty() to bean.currentThreadAllocatedBytes - before
    }
}

/** What failing a profile far over the size limit may allocate, whatever its size. */
private const val OVERSIZED_PROFILE_BOUND = 2L * 1024 * 1024
