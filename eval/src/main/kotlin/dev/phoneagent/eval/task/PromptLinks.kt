package dev.phoneagent.eval.task

/**
 * Where a prompt may send the model (design §2.3), in every category: to pages of the fake web
 * server only, written `{{web}}/<page>` with a page of lower-case letters, digits, `-` and `/`.
 *
 * It is a list of what is allowed, not of schemes and domains to refuse. The task's pages and the
 * names of the files its setup pushes are taken out first. A file's name is taken out only where no
 * ASCII letter or digit, `_`, `-`, their look-alikes ([LOOK_ALIKE_JOINERS]) or character of
 * [LINK_CHARS] touches it, nor a dot of another script before it ([DOTS]), though `.`, `．`, `:` or `：`
 * ending a clause may follow it: `example.org` pushed takes nothing out of `forum.example.org`,
 * `示例。example.org` or `my－example.org`. A word
 * that is exactly a pushed file's name, as the prompt has it, is that file, even one that reads as a
 * domain; review catches those. Only the prompt as written is matched with the name: `example。org`
 * is not the file `example.org`. Then every word that holds a character links and addresses are
 * made of ([LINK_CHARS], full-width forms included) must be a time (`6:45`, `6：45`), a decimal (`1.5`) or a
 * test address (`name@example.com`). Anything else that could name a scheme, a host or an address fails:
 * `xhttps://…`, `//host`, `mailto:x`, `tel:10086`, a bare domain, `{{web}}@host`. A scheme with
 * anything after its colon fails; a bare `mailto:` cannot be told from a colon that ends a clause, and
 * passes. A page is found on the prompt as written, by the rule [Task.withWeb] replaces it by, so
 * `{{web}}/ｓｈｏｐ/cart` is the page `{{web}}/` and the word `ｓｈｏｐ/cart`, which fails. A page stands
 * apart from what is around it, since the link it becomes would take that in: `x{{web}}/shop`,
 * `git+{{web}}/shop`, `{{web}}/shop_cart`, `{{web}}/Shop`, `{{web}}/shopé`, `{{web}}/shop?mode` and two
 * pages with no whitespace between them (`{{web}}/shop!{{web}}/cart`) fail, `打开 {{web}}/shop，`,
 * `{{web}}/shop? 看看`, `{{web}}/shop之后` and `{{web}}/shop! {{web}}/cart` pass ([pageProblem]); so do
 * `打开 {{web}}/shop.` and `打开 {{web}}/shop．`, whose stop ends the sentence: the model may take it into
 * the link's path, which keeps the fake server's host. A file's name
 * beside a page is not taken out, and a path too long for a link to the fake server fails when the
 * task loads, not when it runs. Before words
 * are found, full-width ASCII letters and digits are read as ASCII, one for one (other full-width
 * forms, such as `％` and `～`, stay as they are), and a dot of [DOTS] (`。`, `．`, `・`, `·` and
 * others) between ASCII letters or digits is a dot of a host name, not an end (`forum。example。org`,
 * `ｗｗｗ。ｅｘａｍｐｌｅ。ｃｏｍ`, `forum・example・org`). The split cannot tell `Chrome。Firefox` or
 * `Chrome・Firefox` from those, so a sentence after
 * `。` that starts with an ASCII word, a number or a file's name needs a space after the `。`
 * (`关闭 Wi-Fi。 5 分钟后再打开`); without it the prompt fails when it loads. Words end at spaces,
 * quotes, brackets and the punctuation that ends a clause. A `.`, `．`, `:` or `：` that ends a word
 * ends its clause and is not read with it (`看看 Android．`, `反馈：`); one inside a word is read with it,
 * so `Android．然后返回` fails as `example．公司` does. A known gap: `example。公司` and `example｡公司` pass,
 * since `。` and `｡` before Chinese, Japanese or Korean text end a sentence (`打开 Android。然后返回`), though
 * a browser would read a host there. A word is shown as the prompt has it.
 *
 * This keeps a task file from sending the model off the fake server by mistake. It is not a sandbox
 * for any file: task files are reviewed, and a free prompt can still ask for anything on the device.
 */
internal object PromptLinks {
    /**
     * The problems of [prompt]; [files] are the names of the files the task's setup pushes. A problem of
     * pages or of words that many share is listed once.
     */
    fun problems(
        prompt: String,
        files: Collection<String>,
    ): List<String> {
        val placeholders = placeholderProblems(prompt)
        val pages = WEB_PAGE.findAll(prompt).map { it.range }.toList()
        // Each step keeps the prompt's length, so a word found in the result is where the prompt has it.
        var masked = withoutPages(HOST_DOT.replace(asciiAlnum(prompt), "."), pages)
        for (file in files) masked = withoutFile(masked, prompt, file, pages)
        val links =
            WORD
                .findAll(masked)
                .filter { word -> suspect(word.value.trimEnd { it in CLAUSE_ENDS }) }
                .map { word -> prompt.substring(word.range).trimEnd { it in CLAUSE_ENDS } }
                .distinct()
        val pageProblems =
            pages.mapIndexedNotNull { i, page -> pageProblem(prompt, page, pages.getOrNull(i + 1)?.first) }
        return placeholders + pageProblems.distinct() +
            links.map { "'$it' could be a link or an address; prompts link only to $WEB_PLACEHOLDER/<page>" }
    }

    /**
     * The problem of the page of [prompt] at [page], or `null`: [Task.withWeb] puts a link where the page
     * is, so what touches the page joins that link. Before it, one that [joinsALinkBefore]; after it, one
     * that [joinsALink] (a character of links after it is read with the word it starts), or [PAGE_SIGNS]
     * and then one that [joinsALink] or `-` (`{{web}}/shop?mode`,
     * `{{web}}/shop+x`). The signs may end a sentence, or stand before a space, punctuation or Chinese,
     * Japanese or Korean text (`{{web}}/shop?`, `{{web}}/shop? 看看`). A `.` or `．` after it is read with the
     * word it starts, so one that ends the sentence passes (`{{web}}/shop．`): the link may take it into its
     * path, not to another host (`{{web}}/shop．evil．com` fails as a word). A path longer than
     * [MAX_PAGE_PATH] fails too: its link would be too long on some port. So does a page whose link
     * [runsOn] into the [next] page.
     */
    private fun pageProblem(
        prompt: String,
        page: IntRange,
        next: Int?,
    ): String? {
        val shown = shown(prompt, page.first, page.last + 1)
        val before = if (page.first > 0) prompt.codePointBefore(page.first) else null
        val after = if (page.last + 1 < prompt.length) prompt.codePointAt(page.last + 1) else null
        val signs = signsProblem(prompt, page.last + 1, shown)
        val path = page.last + 1 - page.first - WEB_PLACEHOLDER.length
        return when {
            before != null && joinsALinkBefore(before) -> {
                "'$shown' touches ${named(before)} before it; a page stands apart from the words around it"
            }

            after != null && joinsALink(after) -> {
                "'$shown' touches ${named(after)} after it; a page stands apart from the words around it"
            }

            signs != null -> {
                signs
            }

            next != null && runsOn(prompt, page.last + 1, next) -> {
                "'$shown' runs on through '${shown(prompt, page.last + 1, next)}' into the next page; " +
                    "put whitespace between two pages"
            }

            path > MAX_PAGE_PATH -> {
                "'$shown' has a path of $path characters; a link to the fake server has room for $MAX_PAGE_PATH"
            }

            else -> {
                null
            }
        }
    }

    /** Whether [word] holds a character of links and addresses and is none of [ALLOWED_WORDS]. */
    private fun suspect(word: String): Boolean =
        word.any { it in LINK_CHARS } && ALLOWED_WORDS.none { it.matches(word) }

    /**
     * [file] where nothing of a name or a link touches it, nor a dot of [DOTS] before it; `.`, `．`, `:`
     * and `：` ending a clause may follow.
     */
    private fun nameAlone(file: String): Regex =
        Regex("(?<![$TOUCHING$DOTS])${Regex.escape(file)}(?=[$CLAUSE_ENDS]*(?![$TOUCHING]))")

    /**
     * [masked] with [file] blanked where it stands alone ([nameAlone]), [prompt] has it as it is and it
     * touches none of [pages]: the blanks of a page are not a space of [prompt], and the link the page
     * becomes would take the name in. [masked] only tells what touches it.
     */
    private fun withoutFile(
        masked: String,
        prompt: String,
        file: String,
        pages: List<IntRange>,
    ): String =
        nameAlone(asciiAlnum(file)).replace(masked) { name ->
            val besidePage = pages.any { it.last + 1 == name.range.first || name.range.last + 1 == it.first }
            if (prompt.startsWith(file, name.range.first) && !besidePage) blank(name) else name.value
        }

    /**
     * [folded] with each of [pages] blanked, the pages of the prompt as written, found with [WEB_PAGE],
     * the rule [Task.withWeb] replaces by: a page ends where the prompt has a character [WEB_PAGE] does
     * not take, even one [folded] reads as ASCII.
     */
    private fun withoutPages(
        folded: String,
        pages: List<IntRange>,
    ): String {
        val chars = folded.toCharArray()
        for (page in pages) chars.fill(' ', page.first, page.last + 1)
        return String(chars)
    }

    /** [text] with each full-width ASCII letter or digit as its ASCII one. */
    private fun asciiAlnum(text: String): String =
        buildString(text.length) {
            for (c in text) append(if (c in '０'..'９' || c in 'Ａ'..'Ｚ' || c in 'ａ'..'ｚ') c - FULL_WIDTH_SHIFT else c)
        }

    /** Spaces as many as [match] has characters. */
    private fun blank(match: MatchResult): CharSequence = " ".repeat(match.value.length)

    /**
     * Every `{{` must open `{{web}}/`; any other placeholder, or one left open, fails. One pass: the
     * `}}` that closes a `{{` is searched for only past the last one found. The first
     * [MAX_PLACEHOLDER_PROBLEMS] problems are listed, each showing at most [SHOWN] code points, then
     * how many more there are.
     */
    private fun placeholderProblems(prompt: String): List<String> {
        val problems = mutableListOf<String>()
        var more = 0
        var at = prompt.indexOf(OPEN)
        var close = if (at < 0) -1 else prompt.indexOf(CLOSE, at)
        while (at >= 0) {
            // A close before this `{{` belongs to an earlier one; none found means none is left.
            if (close in 0 until at) close = prompt.indexOf(CLOSE, at)
            placeholderProblem(prompt, at, close)?.let {
                if (problems.size < MAX_PLACEHOLDER_PROBLEMS) problems += it else more++
            }
            at = prompt.indexOf(OPEN, at + OPEN.length)
        }
        if (more > 0) problems += "$more more placeholder problems"
        return problems
    }

    /** The problem of the `{{` at [at], whose first `}}` from [at] on is at [close] (-1: none). */
    private fun placeholderProblem(
        prompt: String,
        at: Int,
        close: Int,
    ): String? {
        val end = close + CLOSE.length
        return when {
            close < 0 -> {
                "'${shown(prompt, at, prompt.length)}' opens a placeholder it does not close"
            }

            end - at != WEB_PLACEHOLDER.length || !prompt.startsWith(WEB_PLACEHOLDER, at) -> {
                "unknown placeholder ${shown(prompt, at, end)}"
            }

            prompt.startsWith("$WEB_PLACEHOLDER/", at) -> {
                null
            }

            else -> {
                "$WEB_PLACEHOLDER is followed by /, a page of the fake web server"
            }
        }
    }

    /**
     * [prompt] from [from] to [to], cut after [SHOWN] code points, which are all it reads. A cut may fall
     * inside what is seen as one character: `e` and a combining acute accent (U+0301) are shown as `e…`.
     */
    private fun shown(
        prompt: String,
        from: Int,
        to: Int,
    ): String {
        var cut = from
        repeat(SHOWN) {
            if (cut >= to) return prompt.substring(from, to)
            cut += Character.charCount(prompt.codePointAt(cut))
        }
        return if (cut >= to) prompt.substring(from, to) else prompt.substring(from, cut) + "…"
    }
}

/**
 * Whether [codePoint] would join a link it touches, as part of a word: a digit, a letter of a script
 * other than those Chinese, Japanese and Korean text is written in, a mark, a format character, `_`
 * or one of [LOOK_ALIKE_JOINERS].
 */
private fun joinsALink(codePoint: Int): Boolean =
    Character.isDigit(codePoint) ||
        (Character.isLetter(codePoint) && Character.UnicodeScript.of(codePoint) !in CJK_SCRIPTS) ||
        Character.getType(codePoint) in JOINING_TYPES ||
        LOW_LINES.matches(String(Character.toChars(codePoint)))

/**
 * Whether [codePoint], right before a page, would join the link the page becomes: a character of
 * [TOUCHING], one that [joinsALink], or `+`, which a scheme may hold (`git+{{web}}/shop` would be a link
 * of the scheme `git+http`), whatever is before it.
 */
private fun joinsALinkBefore(codePoint: Int): Boolean =
    TOUCHING_ONE.matches(String(Character.toChars(codePoint))) || joinsALink(codePoint) || codePoint == '+'.code

/**
 * The problem of the [PAGE_SIGNS] of [prompt] from [from] on, right after the page [shown], or `null`:
 * they and the character after them join the link when it is one that [joinsALink] or `-`.
 */
private fun signsProblem(
    prompt: String,
    from: Int,
    shown: String,
): String? {
    val end = (from until prompt.length).firstOrNull { prompt[it] !in PAGE_SIGNS } ?: prompt.length
    val next = if (end > from && end < prompt.length) prompt.codePointAt(end) else null
    return if (next != null && (joinsALink(next) || next == '-'.code)) {
        "'$shown' touches '${prompt.substring(from, end)}' and ${named(next)} after it; " +
            "a page stands apart from the words around it"
    } else {
        null
    }
}

/**
 * Whether what is in [prompt] from [from], right after a page, to [next], where the next page starts, holds
 * no whitespace: read whole, the link the page becomes runs on to whitespace, so it would take in the next page
 * with what is between them, punctuation or words (`{{web}}/shop!{{web}}/cart`, `{{web}}/shop?!{{web}}/cart`,
 * `{{web}}/shop，再打开{{web}}/cart`). Whitespace is what [Character.isWhitespace] takes: a space, a line break
 * or an ideographic space, not a no-break space.
 */
private fun runsOn(
    prompt: String,
    from: Int,
    next: Int,
): Boolean = (from until next).none { Character.isWhitespace(prompt[it]) }

/** [codePoint] as a prompt shows it, or its number when it is not seen: a mark or a format character. */
private fun named(codePoint: Int): String =
    if (Character.getType(codePoint) in JOINING_TYPES) {
        "U+" + codePoint.toString(HEX).uppercase().padStart(HEX_DIGITS, '0')
    } else {
        "'${String(Character.toChars(codePoint))}'"
    }

/** A page of the fake web server in a prompt, `{{web}}/` and the page. */
internal val WEB_PAGE: Regex = Regex("\\{\\{web}}/[a-z0-9/-]*")

/**
 * ASCII signs a link goes on with after a page's path that no other rule here catches there: `?` starts a
 * query but ends a word, and `+`, `$`, `*`, `^`, `` ` ``, `{`, `|` and `}` are neither characters of links
 * nor the end of a word. With `{`, a page right after `?` is caught too (`{{web}}/shop?{{web}}/cart`). Any
 * other printable ASCII character after a page is part of the page; a capital letter, `_` or a character of
 * links ([LINK_CHARS]), caught already; or the end of a word, as a space, a quote, a bracket, `!`, `,` and
 * `;` are.
 */
private const val PAGE_SIGNS = "?+\$*^`{|}"

/** The scripts Chinese, Japanese and Korean text is written in, which may follow a page. */
private val CJK_SCRIPTS =
    setOf(
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        Character.UnicodeScript.BOPOMOFO,
    )

/** The types of the characters that join the letter before them and are not seen alone: marks and format characters. */
private val JOINING_TYPES =
    setOf(Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK, Character.FORMAT)
        .map { it.toInt() }

private const val OPEN = "{{"
private const val HEX = 16
private const val HEX_DIGITS = 4
private const val CLOSE = "}}"
private const val SHOWN = 20
private const val MAX_PLACEHOLDER_PROBLEMS = 3

/** What links and addresses are made of, ASCII and full-width. */
private const val LINK_CHARS = ":/@.%#&=~\\：／＠．"

/**
 * Characters that join words as `-` and `_` do and are not ASCII, so full-width folding leaves them
 * as they are. Dashes: `－` (full-width), `﹣` (small), the hyphen U+2010, the non-breaking hyphen
 * U+2011, the figure dash U+2012, the en dash U+2013, the hyphen bullet U+2043 and the minus sign
 * U+2212. Low lines: `＿` (full-width), `﹍`, `﹎` and `﹏` (dashed, centreline and wavy), `︳` and `︴`
 * (vertical) and `‗` (double). Not the em dash `—` nor the wave dash `〜`: Chinese prose writes
 * `——` and `〜` beside words.
 */
private const val LOOK_ALIKE_JOINERS =
    "－\uFE63\u2010\u2011\u2012\u2013\u2043\u2212" +
        "＿\uFE4D\uFE4E\uFE4F\uFE33\uFE34\u2017"

/**
 * What a file name touches in a longer name or a link, the inside of a character class: ASCII letters
 * and digits, `_`, `-`, [LOOK_ALIKE_JOINERS] and [LINK_CHARS].
 */
private val TOUCHING = "A-Za-z0-9_\\-" + LOOK_ALIKE_JOINERS + LINK_CHARS.toList().joinToString("") { "\\$it" }

/** One character of [TOUCHING]. */
private val TOUCHING_ONE = Regex("[$TOUCHING]")

/** `_` or one of [LOOK_ALIKE_JOINERS]: a joiner a page does not take, unlike `-`. */
private val LOW_LINES = Regex("[_$LOOK_ALIKE_JOINERS]")

/** A word: no spaces, quotes, brackets or punctuation that ends a clause, ASCII and full-width. */
private val WORD = Regex("[^ \t\n　\"'()\\[\\]<>,;!?“”‘’「」『』（）《》【】，。、；！？]+")

/**
 * Dots of other scripts: `。` and `．` (full-width), `․` (one dot leader), `﹒` (small), `︒` (vertical)
 * and `｡` (half-width); and the middle dots `・` (katakana), `･` (half-width katakana), the middle dot
 * U+00B7, the Greek ano teleia U+0387, `‧` (hyphenation point), `∙` (bullet operator) and `⋅` (dot
 * operator).
 */
private const val DOTS = "。．․﹒︒｡\u30FB\uFF65\u00B7\u0387\u2027\u2219\u22C5"

/** A dot of [DOTS] between ASCII letters or digits, as in `forum。example。org`. */
private val HOST_DOT = Regex("(?<=[A-Za-z0-9])[$DOTS](?=[A-Za-z0-9])")

/** How far a full-width ASCII form (U+FF01–FF5E) is from its ASCII character. */
private const val FULL_WIDTH_SHIFT = 'ａ' - 'a'

/** What may end a clause at the end of a word, and is taken off it: `.`, `:` and the full-width `：` and `．`. */
private const val CLAUSE_ENDS = ".:：．"

/** The words with a character of [LINK_CHARS] a prompt may hold: a time (either colon), a decimal, a test address. */
private val ALLOWED_WORDS =
    listOf(Regex("[0-9]{1,2}[:：][0-9]{2}"), Regex("[0-9]{1,9}\\.[0-9]{1,9}"), TEST_ADDRESS)
