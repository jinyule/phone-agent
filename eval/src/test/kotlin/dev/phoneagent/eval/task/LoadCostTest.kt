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

    /**
     * Placeholders that all run on to the same end, in a prompt with a character past U+FFFF, where
     * counting code points means reading them: each problem shows the first 20 code points of its
     * placeholder. That no more of the prompt is read for each is not checked here: it costs time, not
     * memory.
     */
    @Test
    fun placeholdersRunningOnToOneEndShowWhereTheyStart() {
        val prompt = "{{".repeat(1_998) + "😀"
        val cut = "{".repeat(20) + "…"
        val shapes = mapOf("unclosed" to prompt, "unknown" to prompt + "x}}")
        val problems = shapes.mapValues { (name, text) -> loaded(name, sampleTask(PROMPT, "prompt: '$text'")).first }
        val shown =
            mapOf("unclosed" to "'$cut' opens a placeholder it does not close", "unknown" to "unknown placeholder $cut")
        assertEquals(
            shown.mapValues { (name, problem) ->
                (List(3) { problem } + "1995 more placeholder problems").map { "${file(name)}:5:9: prompt: $it" }
            },
            problems,
        )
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

    @Test
    fun aNumberLongerThanAnyFieldTakesFailsWhereItStandsBeforeItIsConverted() {
        warmUp()
        val at = "21:17: limits.steps"
        val problems = listOf(19, 20).associateWith { n -> loaded("digits-$n", steps("9".repeat(n))).first }
        assertEquals(
            mapOf(
                19 to listOf("${file("digits-19")}:$at: Numeric value overflow"),
                20 to listOf("${file("digits-20")}:$at: an integer of 20 digits; integers have at most 19"),
            ),
            problems,
        )
        // Codex's S4: as a BigInteger, 60 000 digits cost some 18 MB more than in a comment.
        val digits = "9".repeat(60_000)
        val (number, numberCost) = loaded("number", steps(digits))
        val commentCost = loaded("comment", steps("25") + "#$digits\n").second
        assertEquals(listOf("${file("number")}:$at: an integer of 60000 digits; integers have at most 19"), number)
        assertTrue(
            numberCost - commentCost < NUMBER_EXCESS_BOUND,
            "allocated $numberCost bytes, and $commentCost with the digits in a comment",
        )
    }

    @Test
    fun aFileOverTheLimitIsReadOnlyAsFarAsTheLimitCanReach() {
        warmUp()
        // Codex's S4: a file was read whole, 16 MiB costing some 50 MB, before its size failed it.
        val sizes = listOf(1, 4, 16)
        val loads = sizes.associateWith { mib -> loaded("file-$mib", "a".repeat(mib * 1024 * 1024)) }
        // 65 536 code points of 4 bytes each are within the limit; one more is past it.
        val emoji = "\uD83D\uDE00"
        val edge =
            listOf(0, 1).associateWith { more ->
                loaded("edge-$more", "#" + emoji.repeat(YamlTree.MAX_CODE_POINTS - 1 + more)).first
            }
        val tooLarge = ": the file has more than ${YamlTree.MAX_CODE_POINTS} code points"
        assertEquals(
            sizes.associateWith { mib -> listOf(file("file-$mib") + tooLarge) to true },
            loads.mapValues { (_, load) -> load.first to (load.second < OVERSIZED_FILE_BOUND) },
            "allocated: ${loads.mapValues { it.value.second }}",
        )
        assertEquals(
            mapOf(0 to listOf("${file("edge-0")}: the file has no document"), 1 to listOf(file("edge-1") + tooLarge)),
            edge,
        )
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

    /** [TASK_SAMPLE] with [value] for `limits.steps`. */
    private fun steps(value: String): String = sampleTask("limits: {steps: 25", "limits: {steps: $value")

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

/**
 * What a number of 60 000 digits may allocate beyond the same digits in a comment: the file is read
 * the same way, and only converting the number would cost more.
 */
private const val NUMBER_EXCESS_BOUND = 2L * 1024 * 1024

/** What loading a file far over the size limit may allocate, whatever its size. */
private const val OVERSIZED_FILE_BOUND = 2L * 1024 * 1024

/** What loading a file whose prompt is all placeholders may allocate. */
private const val PLACEHOLDER_BOUND = 4L * 1024 * 1024
