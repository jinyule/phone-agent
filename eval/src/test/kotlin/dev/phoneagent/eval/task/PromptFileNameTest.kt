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
 * name or a link is made of touches it, so a domain that holds a pushed name still fails, and dots of
 * other scripts (`。`, `．`, `・`, `·` and others) between ASCII letters or digits are dots of a host
 * name. A character a reader does not see fails. A page stands apart from the words around it, and its
 * path fits a link to the fake server.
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
                // wp04's a-r6 N1: middle dots.
                "katakana-middle-dot" to host(0x30FB),
                "half-width-katakana-middle-dot" to host(0xFF65),
                "middle-dot" to host(0x00B7),
                "greek-ano-teleia" to host(0x0387),
                "hyphenation-point" to host(0x2027),
                "bullet-operator" to host(0x2219),
                "dot-operator" to host(0x22C5),
            )
        assertEquals(
            cells.associate { (name, host) -> name to listOf(link(name, host)) },
            cells.associate { (name, host) -> name to outcome(name, Cell("打开 $host")) },
        )
    }

    @Test
    fun aMiddleDotBeforeAPushedNameTouchesItAndAMiddleDotInChineseTextIsNoDot() {
        val cells =
            mapOf(
                "before-a-name" to Cell("打开 示例${Char(0x30FB)}example.org", "example.org"),
                "between-han" to Cell("打开 设置${Char(0x30FB)}显示"),
                "between-a-word-and-han" to Cell("打开 Wi-Fi${Char(0x00B7)}蓝牙"),
                // As with `。`, the split cannot tell two names from a host.
                "between-two-words" to Cell("打开 Chrome${Char(0x30FB)}Firefox"),
            )
        assertEquals(
            mapOf(
                "before-a-name" to listOf(link("before-a-name", "示例${Char(0x30FB)}example.org")),
                "between-han" to listOf(LOADED),
                "between-a-word-and-han" to listOf(LOADED),
                "between-two-words" to listOf(link("between-two-words", "Chrome${Char(0x30FB)}Firefox")),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun dashesAndLowLinesThatLookLikeJoinersTouchAPushedNameOnEitherSide() {
        // wp04's a-r6 N1: these joined `my` or `old` to a pushed name. Codex's a-r6 M2: every joiner after a name.
        val dashes = listOf(0xFE63, 0x2212, 0x2012, 0x2013, 0x2043)
        val lowLines = listOf(0xFE4D, 0xFE4E, 0xFE4F, 0xFE33, 0xFE34, 0x2017)
        val before =
            dashes.associate { "dash-$it-before" to Cell("打开 my${Char(it)}example.org", "example.org") } +
                lowLines.associate { "low-line-$it-before" to Cell("打开 old${Char(it)}notes.txt", "notes.txt") }
        val after =
            (listOf(0xFF0D, 0x2010, 0x2011, 0xFF3F) + dashes + lowLines).associate {
                "joiner-$it-after" to Cell("打开 notes.txt${Char(it)}archive", "notes.txt")
            }
        val cells = before + after
        assertEquals(
            cells.mapValues { (name, cell) -> listOf(link(name, cell.prompt.removePrefix("打开 "))) },
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun theDashesAndTheWaveDashOfChineseProseDoNotTouchAPushedName() {
        // Not all of Unicode's dashes: `——` and `〜` sit beside words in Chinese prose.
        val cells =
            mapOf(
                "em-dashes-after" to Cell("删掉 notes.txt——别的不动", "notes.txt"),
                "wave-dash-before" to Cell("等一下〜notes.txt 先别动", "notes.txt"),
                "katakana-long-before" to Cell("打开 ノートnotes.txt", "notes.txt"),
            )
        assertEquals(cells.mapValues { listOf(LOADED) }, cells.mapValues { (name, cell) -> outcome(name, cell) })
    }

    @Test
    fun aFormatCharacterInAPromptFailsWhenTheFileLoads() {
        // wp04's a-r6 N1: unseen, each one split `my` from the pushed name, so the name was taken out.
        val unseen =
            mapOf(
                0x00AD to "U+00AD",
                0x200B to "U+200B",
                0x200C to "U+200C",
                0x200D to "U+200D",
                0x2060 to "U+2060",
            )
        assertEquals(
            unseen.values.associateWith {
                listOf(
                    "${dir.resolve(it).resolve(FILE_NAME)}:5:15: character $it is not allowed",
                )
            },
            unseen.entries.associate { (code, name) ->
                name to outcome(name, Cell("打开 my${Char(code)}example.org", "example.org"))
            },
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
    fun aFullWidthFullStopEndsASentenceWhereItEndsAWord() {
        // fix-list-a-r7's to-do (WP11 A r9 Q10): `看看 Android．` failed, `．` being a dot of links too. Inside
        // a word it still is one: between ASCII letters or digits, and before a label such as `公司`.
        val cells =
            mapOf(
                "sentence-end" to Cell("看看 Android．"),
                "before-a-space" to Cell("看看 Android． 然后返回"),
                "before-a-bracket" to Cell("（先看看 Android．）"),
                "after-a-number" to Cell("调到 16．"),
                "after-a-pushed-name" to Cell("删掉 notes.txt．", "notes.txt"),
                "after-a-page" to Cell("打开 {{web}}/shop．"),
                "host-after-a-page" to Cell("打开 {{web}}/shop．evil．com"),
                "between-two-words" to Cell("打开 Chrome．Firefox"),
                "before-han" to Cell("看看 Android．然后返回"),
                "before-a-han-label" to Cell("打开 example．公司"),
                "host-at-a-sentence-end" to Cell("打开 example．com．"),
                "first-in-a-word" to Cell("打开 ．com"),
                "pushed-name-before-a-label" to Cell("打开 notes.txt．com", "notes.txt"),
                "ideographic-between-two-words" to Cell("打开 Chrome。Firefox"),
                "middle-dot-between-two-words" to Cell("打开 Chrome${Char(0x30FB)}Firefox"),
                "fullwidth-colon-before-a-page" to Cell("打开网址：{{web}}/shop"),
            )
        assertEquals(
            mapOf(
                "sentence-end" to listOf(LOADED),
                "before-a-space" to listOf(LOADED),
                "before-a-bracket" to listOf(LOADED),
                "after-a-number" to listOf(LOADED),
                "after-a-pushed-name" to listOf(LOADED),
                "after-a-page" to listOf(LOADED),
                "host-after-a-page" to listOf(link("host-after-a-page", "．evil．com")),
                "between-two-words" to listOf(link("between-two-words", "Chrome．Firefox")),
                "before-han" to listOf(link("before-han", "Android．然后返回")),
                "before-a-han-label" to listOf(link("before-a-han-label", "example．公司")),
                "host-at-a-sentence-end" to listOf(link("host-at-a-sentence-end", "example．com")),
                "first-in-a-word" to listOf(link("first-in-a-word", "．com")),
                "pushed-name-before-a-label" to listOf(link("pushed-name-before-a-label", "notes.txt．com")),
                "ideographic-between-two-words" to listOf(link("ideographic-between-two-words", "Chrome。Firefox")),
                "middle-dot-between-two-words" to
                    listOf(link("middle-dot-between-two-words", "Chrome${Char(0x30FB)}Firefox")),
                "fullwidth-colon-before-a-page" to
                    listOf(touches("fullwidth-colon-before-a-page", "{{web}}/shop", "'：' before")),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aTimeMayHaveAFullWidthColonBetweenItsDigits() {
        // fix-list-a-r7's to-do (WP11 A r9 Q11): `闹钟设成 6：45` failed. A time is what `6:45` is, with
        // either colon: one or two digits, the colon and two digits, the whole word.
        val cells =
            mapOf(
                "time" to Cell("闹钟设成 6：45"),
                "two-digit-hour" to Cell("闹钟设成 16：45"),
                "fullwidth-digits" to Cell("闹钟设成 ０６：４５"),
                "before-a-full-stop" to Cell("闹钟设成 6：45。然后返回"),
                "before-a-fullwidth-full-stop" to Cell("闹钟设成 6：45．"),
                "ascii-colon" to Cell("闹钟设成 6:45"),
                "three-digits-after" to Cell("闹钟设成 6：456"),
                "three-digits-before" to Cell("闹钟设成 123：45"),
                "one-digit-after" to Cell("闹钟设成 6：4"),
                "seconds" to Cell("闹钟设成 6：45：30"),
                "port" to Cell("打开 localhost：8080"),
                "host-and-port" to Cell("打开 10.0.0.1：80"),
                "after-a-page" to Cell("打开 {{web}}/shop：45"),
                "ideographic-between-two-words" to Cell("打开 Chrome。Firefox"),
                "middle-dot-between-two-words" to Cell("打开 Chrome${Char(0x30FB)}Firefox"),
                "host-after-a-page" to Cell("打开 {{web}}/shop．evil．com"),
                "fullwidth-colon-before-a-page" to Cell("打开网址：{{web}}/shop"),
            )
        assertEquals(
            mapOf(
                "time" to listOf(LOADED),
                "two-digit-hour" to listOf(LOADED),
                "fullwidth-digits" to listOf(LOADED),
                "before-a-full-stop" to listOf(LOADED),
                "before-a-fullwidth-full-stop" to listOf(LOADED),
                "ascii-colon" to listOf(LOADED),
                "three-digits-after" to listOf(link("three-digits-after", "6：456")),
                "three-digits-before" to listOf(link("three-digits-before", "123：45")),
                "one-digit-after" to listOf(link("one-digit-after", "6：4")),
                "seconds" to listOf(link("seconds", "6：45：30")),
                "port" to listOf(link("port", "localhost：8080")),
                "host-and-port" to listOf(link("host-and-port", "10.0.0.1：80")),
                "after-a-page" to listOf(link("after-a-page", "：45")),
                "ideographic-between-two-words" to listOf(link("ideographic-between-two-words", "Chrome。Firefox")),
                "middle-dot-between-two-words" to
                    listOf(link("middle-dot-between-two-words", "Chrome${Char(0x30FB)}Firefox")),
                "host-after-a-page" to listOf(link("host-after-a-page", "．evil．com")),
                "fullwidth-colon-before-a-page" to
                    listOf(touches("fullwidth-colon-before-a-page", "{{web}}/shop", "'：' before")),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aPageEndsWhereWithWebEndsItSoAFullWidthPathFails() {
        // Codex's a-r4 S3: `{{web}}/ｓｈｏｐ/cart` loaded, yet withWeb replaces only `{{web}}/` before `ｓｈｏｐ`.
        val ascii = loader.tasks(taskDir("ascii-page", Cell("打开 {{web}}/shop/cart"))).single()
        assertEquals(
            listOf(
                "打开 http://127.0.0.1:43123/shop/cart",
                touches("fullwidth-page", "{{web}}/", "'ｓ' after"),
                link("fullwidth-page", "ｓｈｏｐ/cart"),
            ),
            listOf(ascii.withWeb(PORT)) + outcome("fullwidth-page", Cell("打开 {{web}}/ｓｈｏｐ/cart")),
        )
    }

    @Test
    fun aPageStandsApartFromTheWordsAroundIt() {
        // wp04's a-r6 N2 and Codex's a-r6 S1: what touches a page joins the link withWeb puts there.
        val cells =
            mapOf(
                "letter-before" to Cell("打开 x{{web}}/shop"),
                "scheme-before" to Cell("打开 ftp{{web}}/shop"),
                "fullwidth-letter-before" to Cell("打开 ｘ{{web}}/shop"),
                "hyphen-before" to Cell("打开 -{{web}}/shop"),
                "link-char-before" to Cell("打开 @{{web}}/shop"),
                "fullwidth-colon-before" to Cell("打开网址：{{web}}/shop"),
                "capital-after" to Cell("打开 {{web}}/Shop"),
                "low-line-after" to Cell("打开 {{web}}/shop_cart"),
                "latin-after" to Cell("打开 {{web}}/shopé"),
                // A Cyrillic а (U+0430), which reads as an ASCII a.
                "cyrillic-after" to Cell("打开 {{web}}/shopа"),
                "fullwidth-digit-after" to Cell("打开 {{web}}/shop１"),
                "fullwidth-tail" to Cell("打开 {{web}}/shop/ｃａｒｔ"),
                // wp04's a-r8 S1 (WP11 A r9 Q13): look-alike joiners, and letters and digits beyond the BMP.
                "minus-sign-after" to Cell("打开 {{web}}/shop${Char(0x2212)}cart"),
                "fullwidth-low-line-after" to Cell("打开 {{web}}/shop${Char(0xFF3F)}cart"),
                "fullwidth-hyphen-after" to Cell("打开 {{web}}/shop${Char(0xFF0D)}cart"),
                "wavy-low-line-after" to Cell("打开 {{web}}/shop${Char(0xFE4F)}cart"),
                "supplementary-letter-after" to Cell("打开 {{web}}/shop${codePoint(0x1D41A)}"),
                "supplementary-digit-after" to Cell("打开 {{web}}/shop${codePoint(0x1D7CF)}"),
                "supplementary-han-after" to Cell("打开 {{web}}/shop${codePoint(0x20000)}"),
                // The name pushed is not taken out beside the page either.
                "fullwidth-name-pushed" to Cell("打开 {{web}}/ｎｏｔｅｓ.txt", "ｎｏｔｅｓ.txt"),
            )
        assertEquals(
            mapOf(
                "letter-before" to listOf(touches("letter-before", "{{web}}/shop", "'x' before")),
                "scheme-before" to listOf(touches("scheme-before", "{{web}}/shop", "'p' before")),
                "fullwidth-letter-before" to listOf(touches("fullwidth-letter-before", "{{web}}/shop", "'ｘ' before")),
                "hyphen-before" to listOf(touches("hyphen-before", "{{web}}/shop", "'-' before")),
                "link-char-before" to
                    listOf(touches("link-char-before", "{{web}}/shop", "'@' before"), link("link-char-before", "@")),
                "fullwidth-colon-before" to listOf(touches("fullwidth-colon-before", "{{web}}/shop", "'：' before")),
                "capital-after" to listOf(touches("capital-after", "{{web}}/", "'S' after")),
                "low-line-after" to listOf(touches("low-line-after", "{{web}}/shop", "'_' after")),
                "latin-after" to listOf(touches("latin-after", "{{web}}/shop", "'é' after")),
                "cyrillic-after" to listOf(touches("cyrillic-after", "{{web}}/shop", "'а' after")),
                "fullwidth-digit-after" to listOf(touches("fullwidth-digit-after", "{{web}}/shop", "'１' after")),
                "fullwidth-tail" to listOf(touches("fullwidth-tail", "{{web}}/shop/", "'ｃ' after")),
                "minus-sign-after" to listOf(touches("minus-sign-after", "{{web}}/shop", "'${Char(0x2212)}' after")),
                "fullwidth-low-line-after" to
                    listOf(touches("fullwidth-low-line-after", "{{web}}/shop", "'${Char(0xFF3F)}' after")),
                "fullwidth-hyphen-after" to
                    listOf(touches("fullwidth-hyphen-after", "{{web}}/shop", "'${Char(0xFF0D)}' after")),
                "wavy-low-line-after" to
                    listOf(touches("wavy-low-line-after", "{{web}}/shop", "'${Char(0xFE4F)}' after")),
                "supplementary-letter-after" to
                    listOf(touches("supplementary-letter-after", "{{web}}/shop", "'${codePoint(0x1D41A)}' after")),
                "supplementary-digit-after" to
                    listOf(touches("supplementary-digit-after", "{{web}}/shop", "'${codePoint(0x1D7CF)}' after")),
                "supplementary-han-after" to listOf(LOADED),
                "fullwidth-name-pushed" to
                    listOf(
                        touches("fullwidth-name-pushed", "{{web}}/", "'ｎ' after"),
                        link("fullwidth-name-pushed", "ｎｏｔｅｓ.txt"),
                    ),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aPageMayStandBesideSpacesPunctuationAndChineseJapaneseOrKoreanText() {
        val cells =
            mapOf(
                "space-after" to "打开 {{web}}/shop 看看",
                "comma-after" to "打开 {{web}}/shop，买一把雨伞",
                "full-stop-after" to "打开 {{web}}/shop。然后付款",
                "han-after" to "打开 {{web}}/shop/cart之后",
                "hiragana-after" to "打开 {{web}}/shopの画面",
                "katakana-after" to "打开 {{web}}/shopページ",
                "hangul-after" to "打开 {{web}}/shop페이지",
                "bopomofo-after" to "打开 {{web}}/shopㄅ",
                "han-before" to "打开{{web}}/shop",
                "fullwidth-colon-and-a-space-before" to "打开网址： {{web}}/shop",
            )
        assertEquals(
            cells.mapValues { listOf(LOADED) } +
                ("fullwidth-stop-host" to listOf(link("fullwidth-stop-host", "．evil．com"))),
            cells.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) } +
                ("fullwidth-stop-host" to outcome("fullwidth-stop-host", Cell("打开 {{web}}/shop．evil．com"))),
        )
    }

    @Test
    fun aSignALinkGoesOnWithAfterAPageTouchesItWhenAWordFollows() {
        // Codex's a-r8 S1 and wp04's a-r8 N1 (WP11 A r9 Q12): `?mode` and `+x` loaded, and withWeb made a longer link.
        // Each cell: the prompt, then the signs and the character after them the problem names.
        val touching =
            mapOf(
                "query" to ("打开 {{web}}/shop?mode" to "'?' and 'm'"),
                "plus" to ("打开 {{web}}/shop+extra" to "'+' and 'e'"),
                "plus-x" to ("打开 {{web}}/shop+x 看看" to "'+' and 'x'"),
                "dollar" to ("打开 {{web}}/shop\$x 看看" to "'\$' and 'x'"),
                "star" to ("打开 {{web}}/shop*x 看看" to "'*' and 'x'"),
                "two-signs" to ("打开 {{web}}/shop?+mode" to "'?+' and 'm'"),
                "digit" to ("打开 {{web}}/shop?1" to "'?' and '1'"),
                "fullwidth-letter" to ("打开 {{web}}/shop?ｍｏｄｅ" to "'?' and 'ｍ'"),
                "low-line" to ("打开 {{web}}/shop?_x" to "'?' and '_'"),
                "hyphen" to ("打开 {{web}}/shop?-x" to "'?' and '-'"),
            )
        val loading =
            mapOf(
                "space-then-query" to "打开 {{web}}/shop ?mode",
                "question-then-space" to "能打开 {{web}}/shop? 看看",
                "question-at-the-end" to "能打开 {{web}}/shop?",
                "question-then-han" to "能打开 {{web}}/shop?然后付款",
                "plus-then-space" to "打开 {{web}}/shop+ 看看",
                "full-stop-after" to "打开 {{web}}/shop。然后付款",
                "exclamation-then-word" to "打开 {{web}}/shop!x 看看",
                "apostrophe-then-word" to "打开 {{web}}/shop'x 看看",
                "bracket-then-word" to "打开 {{web}}/shop(x 看看",
                "semicolon-then-word" to "打开 {{web}}/shop;x 看看",
                "comma-then-word" to "打开 {{web}}/shop,x 看看",
                "fullwidth-comma-then-word" to "打开 {{web}}/shop，x 看看",
            )
        // Characters of links after a page fail with the word they start, as before.
        val linked =
            mapOf(
                "tilde-then-word" to "~x",
                "percent-then-word" to "%x",
                "equals-then-word" to "=x",
                "ampersand-then-word" to "&x",
                "colon-then-word" to ":x",
                "full-stop-then-word" to ".x",
            )
        val queryAndALinkWord = "打开 {{web}}/shop?mode=1"
        assertEquals(
            touching.mapValues { (name, cell) -> listOf(touches(name, "{{web}}/shop", "${cell.second} after")) } +
                loading.mapValues { listOf(LOADED) } +
                linked.mapValues { (name, word) -> listOf(link(name, word)) } +
                (
                    "query-and-a-link-word" to
                        listOf(
                            touches("query-and-a-link-word", "{{web}}/shop", "'?' and 'm' after"),
                            link("query-and-a-link-word", "mode=1"),
                        )
                ),
            touching.mapValues { (name, cell) -> outcome(name, Cell(cell.first)) } +
                loading.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) } +
                linked.mapValues { (name, word) -> outcome(name, Cell("打开 {{web}}/shop$word 看看")) } +
                ("query-and-a-link-word" to outcome("query-and-a-link-word", Cell(queryAndALinkWord))),
        )
    }

    @Test
    fun theSameProblemOfManyPagesIsReportedOnce() {
        // wp04's a-r8 N2 (WP11 A r9 Q14): 250 pages glued to an `x` gave 250 lines of one problem.
        val prompt = (List(250) { "x{{web}}/shop" } + List(2) { "{{web}}/Shop" }).joinToString(" ")
        assertEquals(
            listOf(
                touches("many-pages", "{{web}}/shop", "'x' before"),
                touches("many-pages", "{{web}}/", "'S' after"),
            ),
            outcome("many-pages", Cell(prompt)),
        )
    }

    @Test
    fun aMarkOrAFormatCharacterAfterAPageIsNamedByItsNumber() {
        val tail = "after it; a page stands apart from the words around it"
        assertEquals(
            listOf(listOf("'{{web}}/shop' touches U+0301 $tail"), listOf("'{{web}}/shop' touches U+200B $tail")),
            listOf(Char(0x301), Char(0x200B)).map { PromptLinks.problems("打开 {{web}}/shop${it}evil", emptyList()) },
        )
    }

    @Test
    fun aPushedNameBesideAPageIsNotTakenOut() {
        // Codex's a-r6 S1: the blanks of a page made the name after it stand alone.
        val cells =
            mapOf(
                "after-a-page" to Cell("打开 {{web}}/笔记.txt", "笔记.txt"),
                "before-a-page" to Cell("打开 a.笔记{{web}}/shop", "a.笔记"),
                "apart" to Cell("打开 {{web}}/shop 笔记.txt", "笔记.txt"),
            )
        assertEquals(
            mapOf(
                "after-a-page" to listOf(link("after-a-page", "笔记.txt")),
                "before-a-page" to listOf(link("before-a-page", "a.笔记")),
                "apart" to listOf(LOADED),
            ),
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aPathTooLongForALinkToTheFakeServerFailsWhenTheTaskLoads() {
        // Codex's a-r6 S1: 2,040 letters loaded, and only withWeb failed, when the task ran.
        val longest = "/" + "a".repeat(MAX_PAGE_PATH - 1)
        val task = loader.tasks(taskDir("longest", Cell("打开 {{web}}$longest"))).single()
        val shown = "{{web}}/" + "a".repeat(12) + "…"
        assertEquals(
            listOf(
                MAX_PAGE_PATH_ON_A_FIVE_DIGIT_PORT,
                "打开 http://127.0.0.1:65535$longest",
                tooLong("one-more", shown, MAX_PAGE_PATH + 1),
                tooLong("codex-2040", shown, 2_041),
            ),
            listOf(MAX_PAGE_PATH, task.withWeb(65_535)) +
                outcome("one-more", Cell("打开 {{web}}/" + "a".repeat(MAX_PAGE_PATH))) +
                outcome("codex-2040", Cell("打开 {{web}}/" + "a".repeat(2_040))),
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
        // A quote is doubled, as YAML writes it between single quotes.
        val quoted = cell.prompt.replace("'", "''")
        val text = sampleTask(SAMPLE_PROMPT, "prompt: '$quoted'").replace(SAMPLE_HOME, "$SAMPLE_HOME$pushes")
        taskDir.resolve(FILE_NAME).writeText(text)
        return taskDir
    }

    private fun link(
        name: String,
        word: String,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$word' could be a link or an address; " +
            "prompts link only to {{web}}/<page>"

    private fun touches(
        name: String,
        page: String,
        what: String,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$page' touches $what it; " +
            "a page stands apart from the words around it"

    private fun tooLong(
        name: String,
        page: String,
        path: Int,
    ): String =
        "${dir.resolve(name).resolve(FILE_NAME)}:5:9: prompt: '$page' has a path of $path characters; " +
            "a link to the fake server has room for $MAX_PAGE_PATH"

    /** The character of [code], beyond the BMP or not. */
    private fun codePoint(code: Int): String = String(Character.toChars(code))

    /** `forum`, `example` and `org` joined by [dot]. */
    private fun host(dot: Int): String = listOf("forum", "example", "org").joinToString(Char(dot).toString())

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

/** 2,048 characters of a link less the 22 of `http://127.0.0.1:65535`. */
private const val MAX_PAGE_PATH_ON_A_FIVE_DIGIT_PORT = 2_026
