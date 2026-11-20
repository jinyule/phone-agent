package dev.phoneagent.eval.task

/**
 * Where a prompt may send the model (design §2.3), in every category: to pages of the fake web
 * server only, written `{{web}}/<page>` with a page of lower-case letters, digits, `-` and `/`.
 *
 * It is a list of what is allowed, not of schemes and domains to refuse. The task's pages and the
 * names of the files its setup pushes are taken out first. A file's name is taken out only where no
 * ASCII letter or digit, `_`, `-`, their look-alikes ([LOOK_ALIKE_JOINERS]) or character of
 * [LINK_CHARS] touches it, nor a dot of another script before it ([DOTS]), though `.`, `:` or `：`
 * ending a clause may follow it: `example.org` pushed takes nothing out of `forum.example.org`,
 * `示例。example.org` or `my－example.org`. A word
 * that is exactly a pushed file's name, as the prompt has it, is that file, even one that reads as a
 * domain; review catches those. Only the prompt as written is matched with the name: `example。org`
 * is not the file `example.org`. Then every word that holds a character links and addresses are
 * made of ([LINK_CHARS], full-width forms included) must be a time (`6:45`), a decimal (`1.5`) or a
 * test address (`name@example.com`). Anything else that could name a scheme, a host or an address fails:
 * `xhttps://…`, `//host`, `mailto:x`, `tel:10086`, a bare domain, `{{web}}@host`. A scheme with
 * anything after its colon fails; a bare `mailto:` cannot be told from a colon that ends a clause, and
 * passes. A page is found on the prompt as written, by the rule [Task.withWeb] replaces it by, so
 * `{{web}}/ｓｈｏｐ/cart` is the page `{{web}}/` and the word `ｓｈｏｐ/cart`, which fails. Before words
 * are found, full-width ASCII letters and digits are read as ASCII, one for one (other full-width
 * forms, such as `％` and `～`, stay as they are), and `。`, `．`, `․`, `﹒`, `︒` and `｡`
 * between ASCII letters or digits are dots of a host name, not ends (`forum。example。org`,
 * `ｗｗｗ。ｅｘａｍｐｌｅ。ｃｏｍ`). The split cannot tell `Chrome。Firefox` from those, so a sentence after
 * `。` that starts with an ASCII word, a number or a file's name needs a space after the `。`
 * (`关闭 Wi-Fi。 5 分钟后再打开`); without it the prompt fails when it loads. Words end at spaces,
 * quotes, brackets and the punctuation that ends a clause. A word is shown as the prompt has it.
 *
 * This keeps a task file from sending the model off the fake server by mistake. It is not a sandbox
 * for any file: task files are reviewed, and a free prompt can still ask for anything on the device.
 */
internal object PromptLinks {
    /** The problems of [prompt]; [files] are the names of the files the task's setup pushes. */
    fun problems(
        prompt: String,
        files: Collection<String>,
    ): List<String> {
        val placeholders = placeholderProblems(prompt)
        // Each step keeps the prompt's length, so a word found in the result is where the prompt has it.
        var masked = withoutPages(HOST_DOT.replace(asciiAlnum(prompt), "."), prompt)
        for (file in files) masked = withoutFile(masked, prompt, file)
        val links =
            WORD
                .findAll(masked)
                .filter { word -> suspect(word.value.trimEnd { it in CLAUSE_ENDS }) }
                .map { word -> prompt.substring(word.range).trimEnd { it in CLAUSE_ENDS } }
                .distinct()
        return placeholders +
            links.map { "'$it' could be a link or an address; prompts link only to $WEB_PLACEHOLDER/<page>" }
    }

    /** Whether [word] holds a character of links and addresses and is none of [ALLOWED_WORDS]. */
    private fun suspect(word: String): Boolean =
        word.any { it in LINK_CHARS } && ALLOWED_WORDS.none { it.matches(word) }

    /**
     * [file] where nothing of a name or a link touches it, nor a dot of [DOTS] before it; `.`, `:` and
     * `：` ending a clause may follow.
     */
    private fun nameAlone(file: String): Regex =
        Regex("(?<![$TOUCHING$DOTS])${Regex.escape(file)}(?=[$CLAUSE_ENDS]*(?![$TOUCHING]))")

    /**
     * [masked] with [file] blanked where it stands alone ([nameAlone]) and [prompt] has it as it is;
     * [masked] only tells what touches it.
     */
    private fun withoutFile(
        masked: String,
        prompt: String,
        file: String,
    ): String =
        nameAlone(asciiAlnum(file)).replace(masked) { name ->
            if (prompt.startsWith(file, name.range.first)) blank(name) else name.value
        }

    /**
     * [folded] with each page of [prompt] blanked, found on [prompt] as written with [WEB_PAGE], the
     * rule [Task.withWeb] replaces by: a page ends where [prompt] has a character [WEB_PAGE] does not
     * take, even one [folded] reads as ASCII.
     */
    private fun withoutPages(
        folded: String,
        prompt: String,
    ): String {
        val chars = folded.toCharArray()
        for (page in WEB_PAGE.findAll(prompt)) chars.fill(' ', page.range.first, page.range.last + 1)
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
     * [MAX_PLACEHOLDER_PROBLEMS] problems are listed, each showing at most [SHOWN] characters, then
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

    /** [prompt] from [from] to [to], cut after [SHOWN] characters. */
    private fun shown(
        prompt: String,
        from: Int,
        to: Int,
    ): String = if (to - from <= SHOWN) prompt.substring(from, to) else prompt.substring(from, from + SHOWN) + "…"
}

/** A page of the fake web server in a prompt, `{{web}}/` and the page. */
internal val WEB_PAGE: Regex = Regex("\\{\\{web}}/[a-z0-9/-]*")

private const val OPEN = "{{"
private const val CLOSE = "}}"
private const val SHOWN = 20
private const val MAX_PLACEHOLDER_PROBLEMS = 3

/** What links and addresses are made of, ASCII and full-width. */
private const val LINK_CHARS = ":/@.%#&=~\\：／＠．"

/**
 * Characters that join words as `-` and `_` do and are not ASCII, so full-width folding leaves them
 * as they are: `－` and `＿` (full-width), the hyphen U+2010 and the non-breaking hyphen U+2011.
 */
private const val LOOK_ALIKE_JOINERS = "－＿\u2010\u2011"

/**
 * What a file name touches in a longer name or a link, the inside of a character class: ASCII letters
 * and digits, `_`, `-`, [LOOK_ALIKE_JOINERS] and [LINK_CHARS].
 */
private val TOUCHING = "A-Za-z0-9_\\-" + LOOK_ALIKE_JOINERS + LINK_CHARS.toList().joinToString("") { "\\$it" }

/** A word: no spaces, quotes, brackets or punctuation that ends a clause, ASCII and full-width. */
private val WORD = Regex("[^ \t\n　\"'()\\[\\]<>,;!?“”‘’「」『』（）《》【】，。、；！？]+")

/**
 * Dots of other scripts: `。` and `．` (full-width), `․` (one dot leader), `﹒` (small), `︒` (vertical)
 * and `｡` (half-width).
 */
private const val DOTS = "。．․﹒︒｡"

/** A dot of [DOTS] between ASCII letters or digits, as in `forum。example。org`. */
private val HOST_DOT = Regex("(?<=[A-Za-z0-9])[$DOTS](?=[A-Za-z0-9])")

/** How far a full-width ASCII form (U+FF01–FF5E) is from its ASCII character. */
private const val FULL_WIDTH_SHIFT = 'ａ' - 'a'
private const val CLAUSE_ENDS = ".:："
private val ALLOWED_WORDS =
    listOf(Regex("[0-9]{1,2}:[0-9]{2}"), Regex("[0-9]{1,9}\\.[0-9]{1,9}"), TEST_ADDRESS)
