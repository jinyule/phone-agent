package dev.phoneagent.buildlogic

import java.lang.classfile.ClassFile
import java.lang.classfile.constantpool.InterfaceMethodRefEntry
import java.lang.classfile.constantpool.MemberRefEntry
import java.lang.classfile.constantpool.MethodRefEntry

/**
 * The methods that write settings, by declaring class (internal form) and name: the same list as
 * detekt's `ForbiddenMethodCall/secureSettings` in config/detekt/detekt.yml (a test keeps the two
 * equal). Overloads are not told apart: a name stands for all of them.
 */
internal val SETTINGS_WRITERS: Map<String, Set<String>> =
    mapOf(
        "android/provider/Settings\$Secure" to
            setOf("putString", "putInt", "putLong", "putFloat", "setLocationProviderEnabled"),
        "android/provider/Settings\$Global" to setOf("putString", "putInt", "putLong", "putFloat"),
        "android/provider/Settings\$System" to
            setOf("putString", "putInt", "putLong", "putFloat", "putConfiguration", "setShowGTalkServiceStatus"),
        "android/provider/Settings\$NameValueTable" to setOf("putString"),
        "android/content/ContentResolver" to setOf("call"),
        "android/content/ContentProviderClient" to setOf("call"),
    )

/** The one class that may write settings, with its nested and synthetic (`$`) classes. */
internal const val SETTINGS_WRITER = "dev/phoneagent/app/setup/AndroidSecureSettings"

object SettingsWriters {
    /**
     * The classes among [classes] that call a method of [SETTINGS_WRITERS], one line per class and
     * method, sorted; [SETTINGS_WRITER] and its nested classes may. A call is a method reference in
     * the class's constant pool (an invoke instruction's or a method handle's, as a callable
     * reference compiles to), so a string that only names a method is not one. A reference through
     * a subclass among [classes] (javac and Kotlin name the class they call through) counts as
     * through the class it extends; a subclass from a library is not followed. Also a violation:
     * no class under one of [required] (dotted packages) but resource classes, as the scan most
     * likely missed that module's output.
     */
    fun violations(
        classes: List<CompiledClass>,
        required: List<String>,
    ): List<String> {
        val models = classes.associate { it.name to ClassFile.of().parse(it.bytes) }
        val supers = models.mapValues { (_, model) -> model.superclass().map { it.asInternalName() }.orElse(null) }

        fun writerOf(owner: String): String? =
            generateSequence(owner) { supers[it] }.firstOrNull { it in SETTINGS_WRITERS }

        val found = sortedSetOf<String>()
        for ((name, model) in models) {
            if (name == SETTINGS_WRITER || name.startsWith("$SETTINGS_WRITER$")) continue
            for (entry in model.constantPool()) {
                if (entry !is MethodRefEntry && entry !is InterfaceMethodRefEntry) continue
                val ref = entry as MemberRefEntry
                val writer = writerOf(ref.owner().asInternalName()) ?: continue
                val method = ref.name().stringValue()
                if (method in SETTINGS_WRITERS.getValue(writer)) {
                    found += "${dotted(name)} calls ${dotted(writer)}.$method"
                }
            }
        }
        for (pkg in required) {
            val prefix = pkg.replace('.', '/') + "/"
            if (classes.none { it.name.startsWith(prefix) && !isResourceClass(it.name) }) {
                found += "no class under $pkg; were the classes read?"
            }
        }
        return found.toList()
    }

    /**
     * Whether [name] is a generated resource class (`R`, `R$string`): the app's own classes hold
     * one for each library's namespace, so it shows nothing of that library's code was read.
     */
    private fun isResourceClass(name: String): Boolean = name.substringAfterLast('/').substringBefore('$') == "R"

    private fun dotted(name: String): String = name.replace('/', '.')
}
