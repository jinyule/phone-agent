package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Pages of the fake web server in prompts, in task files loaded from disk as the harness loads them: a
 * page ends where [Task.withWeb] ends it, stands apart from the words around it, and its path fits a link
 * to the fake server.
 */
internal class PromptPageTest : TaskFileCells() {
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
        // wp04's a-r8 S1 (WP11 A r9 Q13) and Codex's a-r10 N1 (WP11 r10 R4): every look-alike joiner after a page,
        // written out here rather than taken from what PromptLinks reads them from.
        val joiners =
            listOf(0xFF0D, 0xFE63, 0x2010, 0x2011, 0x2012, 0x2013, 0x2043, 0x2212) +
                listOf(0xFF3F, 0xFE4D, 0xFE4E, 0xFE4F, 0xFE33, 0xFE34, 0x2017)
        val joiner = { code: Int -> "joiner-${code.toString(HEX)}-after" }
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
                // wp04's a-r8 S1 (WP11 A r9 Q13): letters and digits beyond the BMP.
                "supplementary-letter-after" to Cell("打开 {{web}}/shop${codePoint(0x1D41A)}"),
                "supplementary-digit-after" to Cell("打开 {{web}}/shop${codePoint(0x1D7CF)}"),
                "supplementary-han-after" to Cell("打开 {{web}}/shop${codePoint(0x20000)}"),
                // The name pushed is not taken out beside the page either.
                "fullwidth-name-pushed" to Cell("打开 {{web}}/ｎｏｔｅｓ.txt", "ｎｏｔｅｓ.txt"),
            ) + joiners.associate { joiner(it) to Cell("打开 {{web}}/shop${Char(it)}cart") }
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
            ) + joiners.associate { joiner(it) to listOf(touches(joiner(it), "{{web}}/shop", "'${Char(it)}' after")) },
            cells.mapValues { (name, cell) -> outcome(name, cell) },
        )
    }

    @Test
    fun aPlusRightBeforeAPageTouchesIt() {
        // fix05's a-r10 N3 (WP11 r10 R5): `git+{{web}}/shop` loaded, and withWeb made a link of the scheme
        // `git+http`. A `+` right before a page touches it, whatever is before the `+`.
        val touching =
            mapOf(
                "scheme" to "打开 git+{{web}}/shop 看看",
                "letter" to "打开 a+{{web}}/shop",
                "letter-and-digit" to "打开 a1+{{web}}/shop",
                "alone" to "打开 +{{web}}/shop",
                "after-han" to "打开+{{web}}/shop",
            )
        val loading = mapOf("plus-then-a-space" to "打开 + {{web}}/shop", "plus-after" to "打开 {{web}}/shop+ 看看")
        assertEquals(
            touching.mapValues { (name, _) -> listOf(touches(name, "{{web}}/shop", "'+' before")) } +
                loading.mapValues { listOf(LOADED) },
            touching.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) } +
                loading.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) },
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
        val letter = codePoint(0x1D41A)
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
                // fix05's a-r10 N2 (WP11 r10 R3): what follows the signs is read by code point.
                "supplementary-letter" to ("打开 {{web}}/shop?$letter" to "'?' and '$letter'"),
            )
        val loading =
            mapOf(
                "supplementary-han" to "打开 {{web}}/shop?${codePoint(0x20000)}",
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
    fun theOtherAsciiSignsALinkGoesOnWithTouchAPageWhenAWordFollowsThem() {
        // Codex's a-r10 S3 and fix05's N1 (WP11 r10 R2): `^`, `` ` ``, `{`, `|` and `}` loaded, and withWeb made a
        // longer link; so did a page right after `?`. Each cell: the prompt, then the signs and the character
        // after them.
        val touching =
            mapOf(
                "caret" to ("打开 {{web}}/shop^x 看看" to "'^' and 'x'"),
                "grave-accent" to ("打开 {{web}}/shop`x 看看" to "'`' and 'x'"),
                "left-brace" to ("打开 {{web}}/shop{x 看看" to "'{' and 'x'"),
                "vertical-line" to ("打开 {{web}}/shop|x 看看" to "'|' and 'x'"),
                "right-brace" to ("打开 {{web}}/shop}x 看看" to "'}' and 'x'"),
                "question-then-caret" to ("打开 {{web}}/shop?^x 看看" to "'?^' and 'x'"),
                "caret-then-question" to ("打开 {{web}}/shop^?x 看看" to "'^?' and 'x'"),
                "question-then-a-page" to ("打开 {{web}}/shop?{{web}}/cart 看看" to "'?{{' and 'w'"),
            )
        val loading =
            mapOf(
                "caret-then-space" to "打开 {{web}}/shop^ 看看",
                "grave-accent-then-space" to "打开 {{web}}/shop` 看看",
                "left-brace-then-space" to "打开 {{web}}/shop{ 看看",
                "vertical-line-then-space" to "打开 {{web}}/shop| 看看",
                "right-brace-then-space" to "打开 {{web}}/shop} 看看",
                "vertical-line-then-han" to "打开 {{web}}/shop|然后付款",
                "a-page-then-a-space-then-a-page" to "打开 {{web}}/shop {{web}}/cart 看看",
            )
        assertEquals(
            touching.mapValues { (name, cell) -> listOf(touches(name, "{{web}}/shop", "${cell.second} after")) } +
                loading.mapValues { listOf(LOADED) },
            touching.mapValues { (name, cell) -> outcome(name, Cell(cell.first)) } +
                loading.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) },
        )
    }

    @Test
    fun twoPagesWithNoWhitespaceBetweenThemFail() {
        // Read whole, the link the first page becomes runs on to whitespace, and would take in what is between the
        // pages and the next page. Each cell: the prompt, then what is between the two pages.
        val touching =
            mapOf(
                "exclamation" to ("打开 {{web}}/shop!{{web}}/cart 看看" to "!"),
                "fullwidth-comma-and-han" to ("打开 {{web}}/shop，再打开{{web}}/cart" to "，再打开"),
                "question-exclamation" to ("打开 {{web}}/shop?!{{web}}/cart 看看" to "?!"),
                "question-quote" to ("打开 {{web}}/shop?\"{{web}}/cart 看看" to "?\""),
                "question-fullwidth-comma" to ("打开 {{web}}/shop?，{{web}}/cart 看看" to "?，"),
                "question-and-a-word-apart" to ("打开 {{web}}/shop?!x!{{web}}/cart 看看" to "?!x!"),
                "question-and-han" to ("能打开 {{web}}/shop?然后打开{{web}}/cart" to "?然后打开"),
                "no-break-space" to ("打开 {{web}}/shop!${Char(0xA0)}{{web}}/cart 看看" to "!${Char(0xA0)}"),
                "a-long-gap" to ("能打开 {{web}}/shop，${"然".repeat(25)}{{web}}/cart" to "，${"然".repeat(19)}…"),
                // The gap is shown up to the cut whole: the 20th character, the last one shown, is past U+FFFF.
                "emoji-at-the-cut" to ("打开 {{web}}/shop!${"然".repeat(18)}😀!{{web}}/cart" to "!${"然".repeat(18)}😀…"),
                // 20 characters are shown whole, with no ellipsis, though the last one takes two UTF-16 units.
                "emoji-at-twenty" to ("打开 {{web}}/shop!${"然".repeat(18)}😀{{web}}/cart" to "!${"然".repeat(18)}😀"),
            )
        val loading =
            mapOf(
                "exclamation-space" to "打开 {{web}}/shop! {{web}}/cart 看看",
                "fullwidth-comma-space-and-han" to "打开 {{web}}/shop， 再打开{{web}}/cart",
                "question-exclamation-space" to "打开 {{web}}/shop?! {{web}}/cart 看看",
                "question-han-space" to "能打开 {{web}}/shop?然后 打开{{web}}/cart",
                "ideographic-space" to "打开 {{web}}/shop?!${Char(0x3000)}{{web}}/cart",
                // One page, with what follows it, is held to the rules for one page, as before.
                "one-page-question-exclamation-han" to "能打开 {{web}}/shop?!然后付款",
                "one-page-comma-han" to "打开 {{web}}/shop，再打开购物车",
            )
        // What `#` starts is a word of links, which fails as before.
        val hash = "打开 {{web}}/shop#然后{{web}}/cart 看看"
        // Each page is held to the page after it: the first two of four run on into the next one, each its own way.
        val four = "打开 {{web}}/a!{{web}}/b?{{web}}/c! {{web}}/d"
        assertEquals(
            touching.mapValues { (name, cell) -> listOf(runsOn(name, "{{web}}/shop", cell.second)) } +
                loading.mapValues { listOf(LOADED) } +
                ("hash" to listOf(runsOn("hash", "{{web}}/shop", "#然后"), link("hash", "#然后"))) +
                (
                    "four-pages" to
                        listOf(
                            runsOn("four-pages", "{{web}}/a", "!"),
                            touches("four-pages", "{{web}}/b", "'?{{' and 'w' after"),
                        )
                ),
            touching.mapValues { (name, cell) -> outcome(name, Cell(cell.first)) } +
                loading.mapValues { (name, prompt) -> outcome(name, Cell(prompt)) } +
                ("hash" to outcome("hash", Cell(hash))) +
                ("four-pages" to outcome("four-pages", Cell(four))),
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

    /** The character of [code], beyond the BMP or not. */
    private fun codePoint(code: Int): String = String(Character.toChars(code))
}

private const val PORT = 43_123
private const val HEX = 16

/** 2,048 characters of a link less the 22 of `http://127.0.0.1:65535`. */
private const val MAX_PAGE_PATH_ON_A_FIVE_DIGIT_PORT = 2_026
