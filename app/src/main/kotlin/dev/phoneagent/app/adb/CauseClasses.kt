package dev.phoneagent.app.adb

/**
 * The classes along this failure's causes, outermost first, each once, as "a < b": what the log
 * may hold of a failure whose messages may not be logged (the Keystore's, for one).
 */
internal fun Throwable.causeClasses(): String =
    generateSequence(this) { it.cause }
        .map { it.javaClass.name }
        .distinct()
        .joinToString(" < ")
