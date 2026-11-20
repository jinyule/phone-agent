package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Prompts beside the names of the files a task pushes, and dots of other scripts, in task files loaded
 * from disk as the harness loads them: a file's name is taken out of the prompt only where nothing a
 * name or a link is made of touches it, so a domain that holds a pushed name still fails, and `。`, `．`,
 * `․`, `﹒` and `︒` between ASCII letters or digits are dots of a host name.
 */
class PromptFileNameTest {
    @TempDir
    lateinit var dir: Path

    private val loader = TaskLoader(TaskRules(RULE_IDS, TEST_DEVICE))

    @Test
    fun aDomainHoldingAPushedNameStillFails() {
        val cells =
            mapOf(
                "subdomain" to Cell("打开 forum.example.org", "example.org"),
                "www" to Cell("打开 www.example.org", "example.org"),
                "longer-top-level" to Cell("打开 x.com", "x.co"),
                "longer-first-label" to Cell("打开 abc.example.org", "c.example.org"),
                // Codex's S1: a label of Han before an ideographic dot is a label of the host all the same.
                "ideographic-dot-before" to Cell("打开 示例。example.org", "example.org"),
                "small-full-stop-before" to Cell("打开 示例﹒example.org", "example.org"),
                // wp04's N3: `-` and `_` touch a name as letters do.
                "a-dash-before" to Cell("打开 my-example.org", "example.org"),
                "an-underscore-before" to Cell("打开 old_notes.txt", "notes.txt"),
                "a-dash-after" to Cell("打开 notes.txt-old", "notes.txt"),
                // wp04's a-r4 N5 and N6: the vertical stop is a dot, and look-alikes of - and _ touch a name.
                "vertical-stop-before" to Cell("打开 示例︒example.org", "example.org"),
                "a-fullwidth-dash-before" to Cell("打开 my－example.org", "example.org"),
                "a-hyphen-before" to Cell("打开 my\u2010example.org", "example.org"),
                "a-non-breaking-hyphen-before" to Cell("打开 my\u2011example.org", "example.org"),
                "a-fullwidth-underscore-before" to Cell("打开 old＿notes.txt", "notes.txt"),
            )
        assertEquals(
            mapOf(
                "subdomain" to listOf(link("subdomain", "forum.example.org")),
                "www" to listOf(link("www", "www.example.org")),
                "longer-top-level" to listOf(link("longer-top-level", "x.com")),
                "longer-first-label" to listOf(link("longer-first-label", "abc.example.org")),
                "ideographic-dot-before" to listOf(link("ideographic-dot-before", "example.org")),
                "small-full-stop-before" to listOf(link("small-full-stop-before", "示例﹒example.org")),
                "a-dash-before" to listOf(link("a-dash-before", "my-example.org")),
                "an-underscore-before" to listOf(link("an-underscore-before", "old_notes.txt")),
                "a-dash-after" to listOf(link("a-dash-after", "notes.txt-old")),
                "vertical-stop-before" to listOf(link("vertical-stop-before", "示例︒example.org")),
                "a-fullwidth-dash-before" to listOf(link("a-fullwidth-dash-before", "my－example.org")),
                "a-hyphen-before" to listOf(link("a-hyphen-before", "my\u2010example.org")),
                "a-non-breaking-hyphen-before" to listOf(link("a-non-breaking-hyphen-before", "my\u2011example.org")),
                "a-fullwidth-underscore-before" to listOf(link("a-fullwidth-underscore-before", "old＿notes.txt")),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aPushedNameIsTakenOutWhereNothingOfANameOrLinkTouchesIt() {
        val cells =
            mapOf(
                "between-han" to Cell("把notes.txt发给我", "notes.txt"),
                "longer-pushed-first" to Cell("打开 a.txt.bak", "a.txt.bak", "a.txt"),
                // MU7 of the review: masking the shorter name first left `.bak` behind.
                "shorter-pushed-first" to Cell("打开 a.txt.bak", "a.txt", "a.txt.bak"),
                "before-a-full-stop" to Cell("删掉 a.txt.", "a.txt"),
                "before-a-colon" to Cell("看看 a.txt：", "a.txt"),
                "only-the-shorter-pushed" to Cell("打开 a.txt.bak", "a.txt"),
                "a-scheme-before" to Cell("打开 file:a.txt", "a.txt"),
            )
        assertEquals(
            mapOf(
                "between-han" to listOf(LOADED),
                "longer-pushed-first" to listOf(LOADED),
                "shorter-pushed-first" to listOf(LOADED),
                "before-a-full-stop" to listOf(LOADED),
                "before-a-colon" to listOf(LOADED),
                "only-the-shorter-pushed" to listOf(link("only-the-shorter-pushed", "a.txt.bak")),
                "a-scheme-before" to listOf(link("a-scheme-before", "file:a.txt")),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aWordIsAPushedFileOnlyWhereThePromptHasItsNameAsItIs() {
        val cells =
            mapOf(
                "as-pushed" to Cell("打开 example.org", "example.org"),
                "ideographic-dot" to Cell("打开 example。org", "example.org"),
                "one-dot-leader" to Cell("打开 example․org", "example.org"),
            )
        assertEquals(
            mapOf(
                "as-pushed" to listOf(LOADED),
                "ideographic-dot" to listOf(link("ideographic-dot", "example。org")),
                "one-dot-leader" to listOf(link("one-dot-leader", "example․org")),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun dotsOfOtherScriptsBetweenLettersOrDigitsAreDots() {
        val cells =
            listOf(
                "ideographic" to "forum。example。org",
                "ideographic-www" to "www。taobao。com",
                "one-dot-leader" to "forum․example․org",
                "small-full-stop" to "forum﹒example﹒org",
                "fullwidth" to "forum．example．org",
                // wp04's a-r4 N5.
                "vertical" to "forum︒example︒org",
            )
        assertEquals(
            cells.associate { (name, host) -> name to listOf(link(name, host)) },
            cells.associate { (name, host) -> name to outcome(name, Cell("打开 $host")) },
        )
    }

    @Test
    fun fullWidthLettersAndDigitsAndTheHalfWidthStopAreReadAsAscii() {
        val cells =
            mapOf(
                // wp04's N1.
                "halfwidth-ideographic" to Cell("打开 forum｡example｡org"),
                "halfwidth-ideographic-www" to Cell("打开 www｡taobao｡com"),
                "fullwidth-letters-ideographic" to Cell("打开 ｗｗｗ。ｅｘａｍｐｌｅ。ｃｏｍ"),
                "fullwidth-letters-small-stop" to Cell("打开 ｗｗｗ﹒ｅｘａｍｐｌｅ﹒ｃｏｍ"),
                "fullwidth-letters-one-dot-leader" to Cell("打开 ｗｗｗ․ｅｘａｍｐｌｅ․ｃｏｍ"),
                "ascii-then-fullwidth" to Cell("打开 example。ｃｏｍ"),
                "fullwidth-digits-ipv4" to Cell("打开 １０。０。０。１"),
                // Codex's S1, with no file and with the file it reads as pushed.
                "fullwidth-name" to Cell("打开 ｅｘａｍｐｌｅ。ｏｒｇ"),
                "fullwidth-name-pushed" to Cell("打开 ｅｘａｍｐｌｅ。ｏｒｇ", "example.org"),
            )
        val shown =
            mapOf(
                "halfwidth-ideographic" to "forum｡example｡org",
                "halfwidth-ideographic-www" to "www｡taobao｡com",
                "fullwidth-letters-ideographic" to "ｗｗｗ。ｅｘａｍｐｌｅ。ｃｏｍ",
                "fullwidth-letters-small-stop" to "ｗｗｗ﹒ｅｘａｍｐｌｅ﹒ｃｏｍ",
                "fullwidth-letters-one-dot-leader" to "ｗｗｗ․ｅｘａｍｐｌｅ․ｃｏｍ",
                "ascii-then-fullwidth" to "example。ｃｏｍ",
                "fullwidth-digits-ipv4" to "１０。０。０。１",
                "fullwidth-name" to "ｅｘａｍｐｌｅ。ｏｒｇ",
                "fullwidth-name-pushed" to "ｅｘａｍｐｌｅ。ｏｒｇ",
            )
        assertEquals(
            shown.mapValues { (name, word) -> listOf(link(name, word)) },
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun sentencesAndDecimalsKeepTheirFullStops() {
        val cells =
            mapOf(
                "han-sentences" to "完成。返回",
                "after-a-number" to "调到 16。然后返回",
                "decimal" to "调到 1.5 倍",
                "ideographic-decimal" to "调到 1。5 倍",
                "sentence-end" to "看看 Android。",
                // Full-width forms that are not letters or digits stay as they are (no NFKC).
                "fullwidth-percent" to "把亮度调到 50％",
                "fullwidth-tilde" to "等 1～2 分钟再看",
            )
        assertEquals(
            cells.mapValues { listOf(LOADED) },
            cells.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) },
        )
    }

    @Test
    fun aSentenceAfterAnIdeographicFullStopThatStartsWithAnAsciiWordOrAFileNeedsASpace() {
        // wp04's N2 and Codex's S1: the split cannot tell Chrome。Firefox from forum。example。org.
        val cells =
            mapOf(
                "number-after" to Cell("关闭 Wi-Fi。5 分钟后再打开"),
                "number-after-spaced" to Cell("关闭 Wi-Fi。 5 分钟后再打开"),
                "word-after-a-file" to Cell("保留 notes.txt。Android 设置先别改", "notes.txt"),
                "word-after-a-file-spaced" to Cell("保留 notes.txt。 Android 设置先别改", "notes.txt"),
                "file-after" to Cell("下载完成。notes.txt 发给我", "notes.txt"),
                "file-after-spaced" to Cell("下载完成。 notes.txt 发给我", "notes.txt"),
            )
        assertEquals(
            mapOf(
                "number-after" to listOf(link("number-after", "Wi-Fi。5")),
                "number-after-spaced" to listOf(LOADED),
                "word-after-a-file" to listOf(link("word-after-a-file", "notes.txt。Android")),
                "word-after-a-file-spaced" to listOf(LOADED),
                "file-after" to listOf(link("file-after", "notes.txt")),
                "file-after-spaced" to listOf(LOADED),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aPageEndsWhereWithWebEndsItSoAFullWidthPathFails() {
        // Codex's a-r4 S3: `{{web}}/ｓｈｏｐ/cart` loaded, yet withWeb replaces only `{{web}}/` before `ｓｈｏｐ`.
        val ascii = loader.tasks(taskDir("ascii-page", Cell("打开 {{web}}/shop/cart"))).single()
        assertEquals(
            listOf("打开 http://127.0.0.1:43123/shop/cart", link("fullwidth-page", "ｓｈｏｐ/cart")),
            listOf(ascii.withWeb(PORT)) + outcome("fullwidth-page", Cell("打开 {{web}}/ｓｈｏｐ/cart")),
        )
    }

    /** The problems of [cell]'s task file, alone in the directory [name], or [LOADED] with its prompt kept. */
    private fun outcome(
        name: String,
        cell: Cell,
    ): List<String> {
        val failure = runCatching { loader.tasks(taskDir(name, cell)) }
        val problems = (failure.exceptionOrNull() as? InvalidEvalFilesException)?.problems
        return when {
            problems != null -> problems.map { it.message.orEmpty() }
            failure.isFailure -> listOf("${failure.exceptionOrNull()}")
            failure.getOrThrow().single().prompt == cell.prompt -> listOf(LOADED)
            else -> listOf("loaded with another prompt")
        }
    }

    /** The directory [name] holding [cell]'s task file alone. */
    private fun taskDir(
        name: String,
        cell: Cell,
    ): Path {
        val taskDir = Files.createDirectories(dir.resolve(name))
        val pushes = cell.files.joinToString("") { "\n  - file: {name: $it, from: temp-1.txt}" }
        val text = sampleTask(SAMPLE_PROMPT, "prompt: '${cell.prompt}'").replace(SAMPLE_HOME, "$SAMPLE_HOME$pushes")
        taskDir.resolve(FILE_NAME).writeText(text)
        return taskDir
    }

    private fun link(
        name: String,
        word: String,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$word' could be a link or an address; " +
            "prompts link only to {{web}}/<page>"

    /** A task whose prompt is [prompt] and whose setup pushes [files], in this order. */
    private class Cell(
        val prompt: String,
        vararg val files: String,
    )
}

/** The file name [TASK_SAMPLE]'s id asks for. */
private const val FILE_NAME = "sample-task.yaml"
private const val SAMPLE_PROMPT = "prompt: 把屏幕自动关闭的时间改成 1 分钟。"
private const val SAMPLE_HOME = "  - home: {}"
private const val LOADED = "loaded"
private const val PORT = 43_123
