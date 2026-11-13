// What Canary.kt imports from another file (never compiled): a val that is no `const val`, so a
// regex built from it in another file is unresolved.
package canary.support

val LOOSE: String = "a"
