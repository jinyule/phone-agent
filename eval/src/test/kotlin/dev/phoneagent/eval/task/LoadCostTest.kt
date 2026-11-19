package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import com.sun.management.ThreadMXBean as AllocationBean

/**
 * Task files whose reading would cost more than their size suggests, loaded from disk as the
 * harness loads them: they fail early, with few and short problems, and allocate a bounded amount.
 * The bounds are far above what a fixed reader allocates and far below what the shapes cost
 * unbounded (a long key copied into the path of every node under it, a placeholder scanned to the
 * end of the prompt for every `{{`), so they pin the growth, not the speed.
 */
class LoadCostTest {
    @TempDir
    lateinit var dir: Path

    private val loader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    @Test
    fun aLongKeyFailsWhereItStartsBeforeAnyPathHoldsIt() {
        val items = 4_000
        val shapes =
            mapOf(
                // wp04's shape: one explicit key as long as the file allows, over a list of 4 000 items.
                "long-key" to "? " + "a".repeat(YamlTree.MAX_CODE_POINTS - 16 - 2 * items) + "\n: [" +
                    List(items) { "1" }.joinToString(",") + "]\n",
                // Codex's shape: an explicit key below the root, over a list, both scaled together.
                "deep-key" to "setup:\n  - ? " + "a".repeat(16 * 2048) + "\n    : [" + "0,".repeat(2048) + "0]\n",
            )
        warmUp()
        val loads = shapes.mapValues { (name, text) -> loaded(name, text) }
        val key = "key 'aaaaaaaaaaaaaaaa…' has more than 64 characters"
        assertEquals(
            mapOf(
                "long-key" to (listOf("${file("long-key")}:1:3: $key") to true),
                "deep-key" to (listOf("${file("deep-key")}:2:7: setup[0]: $key") to true),
            ),
            loads.mapValues { (_, load) -> load.first to (load.second < LONG_KEY_BOUND) },
            "allocated: ${loads.mapValues { it.value.second }}",
        )
    }

    @Test
    fun theLongestPathsTheLimitsAllowStayWithinTheBound() {
        // 30 mappings in the root, each under a key of 64 characters, then a list of 4 000 items: every
        // item's path holds all 31 keys. Only the limits bound what these paths hold.
        val key = "k".repeat(YamlTree.MAX_KEY_LENGTH)
        val text = "{$key: ".repeat(31) + "[" + "0,".repeat(3_999) + "0]" + "}".repeat(31) + "\n"
        warmUp()
        val (problems, allocated) = loaded("deepest", text)
        assertEquals(listOf("${file("deepest")}:1:68: $key: unknown key '$key'"), problems)
        assertTrue(allocated < DEEPEST_PATHS_BOUND, "allocated $allocated bytes")
    }

    @Test
    fun aKeyOf64CharactersIsANameAndOneOf65IsNot() {
        val keys = listOf(64, 65).associateWith { "s".repeat(it) }
        val problems =
            keys.mapValues { (length, key) ->
                loaded("key-$length", sampleTask("limits: {steps: 25", "limits: {$key: 1, steps: 25")).first
            }
        assertEquals(
            mapOf(
                64 to listOf("${file("key-64")}:21:76: limits.${keys[64]}: unknown key '${keys[64]}'"),
                65 to listOf("${file("key-65")}:21:10: limits: key 'ssssssssssssssss…' has more than 64 characters"),
            ),
            problems,
        )
    }

    @Test
    fun placeholdersAreScannedOnceAndTheirProblemsAreFewAndShort() {
        val prompt = "{{".repeat(1_990) + "x}}"
        warmUp()
        val (problems, allocated) = loaded("placeholders", sampleTask(PROMPT, "prompt: '$prompt'"))
        val shown = "t.yaml:5:9: prompt: unknown placeholder {{{{{{{{{{{{{{{{{{{{…"
        assertEquals(
            listOf(shown, shown, shown, "t.yaml:5:9: prompt: 1987 more placeholder problems").map {
                it.replace("t.yaml", file("placeholders"))
            },
            problems,
        )
        assertTrue(allocated < PLACEHOLDER_BOUND, "allocated $allocated bytes")
    }

    @Test
    fun anUnclosedPlaceholderShowsAShortExcerpt() {
        val problems = loaded("unclosed", sampleTask(PROMPT, "prompt: '看 {{" + "x".repeat(3_000) + "'")).first
        assertEquals(
            listOf("${file("unclosed")}:5:9: prompt: '{{xxxxxxxxxxxxxxxxxx…' opens a placeholder it does not close"),
            problems,
        )
    }

    @Test
    fun aPromptOverTheLimitIsNotReadFurther() {
        val prompt = "{{".repeat(4_000) + "x}}"
        warmUp()
        val (problems, allocated) = loaded("too-long", sampleTask(PROMPT, "prompt: '$prompt'"))
        assertEquals(listOf("${file("too-long")}:5:9: prompt: has 8003 characters, not 1..4000"), problems)
        assertTrue(allocated < PLACEHOLDER_BOUND, "allocated $allocated bytes")
    }

    /** The problems of [text], a task file alone in the directory [name], and the bytes loading it allocated. */
    private fun loaded(
        name: String,
        text: String,
    ): Pair<List<String>, Long> {
        val taskDir = Files.createDirectories(dir.resolve(name))
        taskDir.resolve(FILE_NAME).writeText(text)
        val bean = ManagementFactory.getThreadMXBean() as AllocationBean
        val before = bean.currentThreadAllocatedBytes
        val failure = runCatching { loader.tasks(taskDir) }.exceptionOrNull()
        val allocated = bean.currentThreadAllocatedBytes - before
        val problems =
            (failure as? InvalidEvalFilesException)?.problems?.map { it.message.orEmpty() } ?: listOf("$failure")
        return problems to allocated
    }

    private fun file(name: String): String = dir.resolve(name).resolve(FILE_NAME).toString()

    /** Loads a task once, so the classes and patterns loading needs are there before anything is measured. */
    private fun warmUp() {
        loaded("warm-up", TASK_SAMPLE)
    }
}

/** The file name [TASK_SAMPLE]'s id asks for. */
private const val FILE_NAME = "sample-task.yaml"
private const val PROMPT = "prompt: 把屏幕自动关闭的时间改成 1 分钟。"

/** What loading a file with one key over the limit may allocate. */
private const val LONG_KEY_BOUND = 32L * 1024 * 1024

/**
 * What loading the longest paths the limits allow may allocate: [YamlTree.MAX_NODES] paths of
 * [YamlTree.MAX_DEPTH] keys of [YamlTree.MAX_KEY_LENGTH] characters, about 8 M characters held.
 */
private const val DEEPEST_PATHS_BOUND = 128L * 1024 * 1024

/** What loading a file whose prompt is all placeholders may allocate. */
private const val PLACEHOLDER_BOUND = 4L * 1024 * 1024
