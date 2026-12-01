package dev.phoneagent.app.adb

import java.util.Collections
import java.util.IdentityHashMap

/**
 * The classes along this failure's causes, outermost first, each once, as "a < b": what the log
 * may hold of a failure whose messages may not be logged (the Keystore's, for one). The walk ends
 * at a failure it met before, by identity: causes may form a loop, as [Throwable.initCause] allows.
 */
internal fun Throwable.causeClasses(): String {
    val met = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }
        .takeWhile(met::add)
        .map { it.javaClass.name }
        .distinct()
        .joinToString(" < ")
}
