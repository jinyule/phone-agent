package dev.phoneagent.core.model.anthropic

/**
 * Whether [shown] shows nothing that [ideal] masks: each run of [shown] between masks
 * ([Redactor.MASK]) lies, in order, inside a run of [ideal] between masks, several runs of [shown]
 * in one run of [ideal] allowed. Each run is looked for from where the one before it was found, by
 * Knuth–Morris–Pratt, so the check is linear in the lengths of both: a plain search goes back over
 * the text after each partial match, and a long run of one repeated character makes it quadratic.
 */
internal fun showsNoMore(
    shown: String,
    ideal: String,
): Boolean {
    val runs = ideal.split(Redactor.MASK)
    var run = 0
    var from = 0
    for (piece in shown.split(Redactor.MASK).filter { it.isNotEmpty() }) {
        val prefixes = prefixTable(piece)
        var at = runs[run].indexOf(piece, prefixes, from)
        while (at < 0 && run + 1 < runs.size) {
            run++
            at = runs[run].indexOf(piece, prefixes, 0)
        }
        if (at < 0) return false
        from = at + piece.length
    }
    return true
}

/** For each prefix of [piece], the length of its longest proper prefix that is also its suffix. */
private fun prefixTable(piece: String): IntArray {
    val table = IntArray(piece.length)
    var matched = 0
    for (i in 1 until piece.length) {
        while (matched > 0 && piece[i] != piece[matched]) matched = table[matched - 1]
        if (piece[i] == piece[matched]) matched++
        table[i] = matched
    }
    return table
}

/** The index of the first [piece] in this text at or after [from], or -1; [prefixes] is its [prefixTable]. */
private fun String.indexOf(
    piece: String,
    prefixes: IntArray,
    from: Int,
): Int {
    var matched = 0
    var i = from
    while (i < length && matched < piece.length) {
        while (matched > 0 && this[i] != piece[matched]) matched = prefixes[matched - 1]
        if (this[i] == piece[matched]) matched++
        i++
    }
    return if (matched == piece.length) i - piece.length else -1
}
