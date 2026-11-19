package dev.phoneagent.eval.task

/**
 * Where a prompt may send the model (design §2.3), in every category: to pages of the fake web
 * server only, written `{{web}}/<page>` with a page of lower-case letters, digits, `-` and `/`.
 *
 * It is a list of what is allowed, not of schemes and domains to refuse. The task's pages and the
 * names of the files its setup pushes are taken out first; then every word that holds a character
 * links and addresses are made of ([LINK_CHARS], full-width forms included) must be a time (`6:45`),
 * a decimal (`1.5`) or a test address (`name@example.com`). Anything else that could name a scheme,
 * a host or an address fails: `xhttps://…`, `//host`, `mailto:`, `tel:`, a bare domain, `{{web}}@host`.
 * Words end at spaces, quotes, brackets and the punctuation that ends a clause.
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
        var masked = WEB_PAGE.replace(prompt, " ")
        for (file in files.sortedByDescending { it.length }) masked = masked.replace(file, " ")
        val words = masked.split(WORD_ENDS).map { word -> word.trimEnd { it in CLAUSE_ENDS } }
        val links =
            words.filter { word -> word.any { it in LINK_CHARS } && ALLOWED_WORDS.none { it.matches(word) } }.distinct()
        return placeholders +
            links.map { "'$it' could be a link or an address; prompts link only to $WEB_PLACEHOLDER/<page>" }
    }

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

/** Spaces, quotes, brackets and the punctuation that ends a clause, ASCII and full-width. */
private val WORD_ENDS = Regex("[ \t\n　\"'()\\[\\]<>,;!?“”‘’「」『』（）《》【】，。、；！？]+")
private const val CLAUSE_ENDS = ".:："
private val ALLOWED_WORDS =
    listOf(Regex("[0-9]{1,2}:[0-9]{2}"), Regex("[0-9]{1,9}\\.[0-9]{1,9}"), TEST_ADDRESS)
