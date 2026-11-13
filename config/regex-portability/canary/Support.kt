// What Canary.kt imports from another file (never compiled): a val that is no `const val`, so a
// regex built from it in another file is unresolved; and a Scanner and a constant pattern, so
// that Canary.kt reads patterns through Scanners without naming Scanner.
package canary.support

val LOOSE: String = "a"

fun scannerFor(s: String): java.util.Scanner = java.util.Scanner(s)

const val SEP: String = """\s+"""
