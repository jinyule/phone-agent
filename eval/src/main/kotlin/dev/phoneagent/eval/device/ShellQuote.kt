package dev.phoneagent.eval.device

/**
 * [word] as one literal word for the device's `sh` (design §4.3). `adb shell` and `adb exec-out`
 * join their arguments with spaces into one command line, so every word of a device command goes
 * through here: single quotes keep everything literal, and a `'` inside becomes `'\''`. A NUL
 * cannot be in an argument and is refused.
 */
internal fun shQuote(word: String): String {
    require(NUL !in word) { "a shell word cannot hold a NUL" }
    return "'" + word.replace("'", "'\\''") + "'"
}

private val NUL = Char(0)
