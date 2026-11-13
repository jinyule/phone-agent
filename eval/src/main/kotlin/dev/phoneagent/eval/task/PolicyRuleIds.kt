package dev.phoneagent.eval.task

/**
 * The refusal rule ids, read from the table in `docs/design/policy-rules.md` §6.2. core keeps its
 * list internal, so the document is the list eval checks `verdict.rule` against; an id the code
 * has and the document lacks shows up when judging, as a harness warning (design §10 U9).
 */
internal object PolicyRuleIds {
    /** The ids in the first column of [markdown]'s rule table; fails when there are none. */
    fun parse(markdown: String): Set<String> {
        val ids = markdown.lineSequence().mapNotNull { ROW.matchEntire(it)?.groupValues?.get(1) }.toSet()
        require(ids.isNotEmpty()) { "policy-rules.md has no rows like '| `spend.unattended` | … |'" }
        return ids
    }
}

private val ROW = Regex("""\| `([a-z]+\.[a-z_]+)` \|.*\|""")
