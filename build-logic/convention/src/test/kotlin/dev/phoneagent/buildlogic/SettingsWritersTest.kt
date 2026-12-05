package dev.phoneagent.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.classfile.ClassFile
import java.lang.constant.ClassDesc
import java.lang.constant.ConstantDescs
import java.lang.constant.MethodTypeDesc
import javax.tools.ToolProvider

class SettingsWritersTest {
    @TempDir
    lateinit var dir: File

    /** A class from each required package, so that the scan is not reported as incomplete. */
    private val present =
        listOf(
            caller("dev/phoneagent/app/Present", "java/lang/Object", "hashCode"),
            caller("dev/phoneagent/privileged/Present", "java/lang/Object", "hashCode"),
        )

    private fun violations(classes: List<CompiledClass>): List<String> =
        SettingsWriters.violations(present + classes, REQUIRED)

    @Test
    fun `a call of each method that writes settings is a violation`() {
        val writers =
            listOf(
                "android/provider/Settings\$Secure" to "putString",
                "android/provider/Settings\$Secure" to "putInt",
                "android/provider/Settings\$Secure" to "putLong",
                "android/provider/Settings\$Secure" to "putFloat",
                "android/provider/Settings\$Secure" to "setLocationProviderEnabled",
                "android/provider/Settings\$Global" to "putString",
                "android/provider/Settings\$Global" to "putInt",
                "android/provider/Settings\$Global" to "putLong",
                "android/provider/Settings\$Global" to "putFloat",
                "android/provider/Settings\$System" to "putString",
                "android/provider/Settings\$System" to "putInt",
                "android/provider/Settings\$System" to "putLong",
                "android/provider/Settings\$System" to "putFloat",
                "android/provider/Settings\$System" to "putConfiguration",
                "android/provider/Settings\$System" to "setShowGTalkServiceStatus",
                "android/provider/Settings\$NameValueTable" to "putString",
                "android/content/ContentResolver" to "call",
                "android/content/ContentProviderClient" to "call",
            )
        val classes = writers.mapIndexed { i, (owner, method) -> caller("dev/phoneagent/app/W$i", owner, method) }
        assertEquals(
            writers
                .mapIndexed {
                    i,
                    (owner, method),
                    ->
                    "dev.phoneagent.app.W$i calls ${owner.replace('/', '.')}.$method"
                }.sorted(),
            violations(classes),
        )
    }

    @Test
    fun `an interface method reference is read as well`() {
        assertEquals(
            listOf("dev.phoneagent.app.I calls android.content.ContentResolver.call"),
            violations(listOf(caller("dev/phoneagent/app/I", "android/content/ContentResolver", "call", iface = true))),
        )
    }

    @Test
    fun `a call through a subclass in the scan counts, through any depth`() {
        val classes =
            listOf(
                caller(
                    "dev/phoneagent/app/Table",
                    "dev/phoneagent/app/Table",
                    "putString",
                    "android/provider/Settings\$NameValueTable",
                ),
                caller("dev/phoneagent/app/Deeper", "dev/phoneagent/app/Deeper", "call", "dev/phoneagent/app/Resolver"),
                caller(
                    "dev/phoneagent/app/Resolver",
                    "java/lang/Object",
                    "hashCode",
                    "android/content/ContentResolver",
                ),
                // A method of the subclass's own name that the table does not list for its superclass.
                caller("dev/phoneagent/app/Own", "dev/phoneagent/app/Table", "call"),
            )
        assertEquals(
            listOf(
                "dev.phoneagent.app.Deeper calls android.content.ContentResolver.call",
                "dev.phoneagent.app.Table calls android.provider.Settings\$NameValueTable.putString",
            ),
            violations(classes),
        )
    }

    @Test
    fun `a module that was not read is reported`() {
        assertEquals(
            listOf("no class under dev.phoneagent.privileged; were the classes read?"),
            SettingsWriters.violations(listOf(present.first()), REQUIRED),
        )
    }

    @Test
    fun `a module's resource classes, which the app holds for it, do not show its classes were read`() {
        val resources =
            listOf(
                caller("dev/phoneagent/privileged/R", "java/lang/Object", "hashCode"),
                caller("dev/phoneagent/privileged/R\$string", "java/lang/Object", "hashCode"),
            )
        assertEquals(
            listOf("no class under dev.phoneagent.privileged; were the classes read?"),
            SettingsWriters.violations(listOf(present.first()) + resources, REQUIRED),
        )
        val read = caller("dev/phoneagent/privileged/Rx", "java/lang/Object", "hashCode")
        assertEquals(
            emptyList<String>(),
            SettingsWriters.violations(listOf(present.first()) + resources + read, REQUIRED),
        )
    }

    @Test
    fun `in javac output only AndroidSecureSettings and its nested classes may write, and reading is not writing`() {
        val sources =
            STUBS +
                mapOf(
                    "dev/phoneagent/app/setup/AndroidSecureSettings.java" to
                        "package dev.phoneagent.app.setup;\nimport android.provider.Settings;\n" +
                        "public class AndroidSecureSettings {\n" +
                        "    static boolean put() { return Settings.Secure.putString(null, \"a\", \"b\"); }\n" +
                        "    static Runnable later() { return () -> Settings.Secure.putInt(null, \"a\", 1); }\n" +
                        "    static Runnable anonymous() {\n" +
                        "        return new Runnable() {\n" +
                        "            public void run() { Settings.Global.putInt(null, \"a\", 1); }\n" +
                        "        };\n" +
                        "    }\n" +
                        "    static class Nested { void run() { Settings.System.putInt(null, \"a\", 1); } }\n}\n",
                    "dev/phoneagent/app/setup/Other.java" to
                        "package dev.phoneagent.app.setup;\n" +
                        "class Other {\n" +
                        "    void run() { android.provider.Settings.Secure.putString(null, \"a\", \"b\"); }\n}\n",
                    "dev/phoneagent/app/setup/AndroidSecureSettingsHelper.java" to
                        "package dev.phoneagent.app.setup;\n" +
                        "class AndroidSecureSettingsHelper {\n" +
                        "    void run() { android.provider.Settings.Secure.putInt(null, \"a\", 1); }\n}\n",
                    "dev/phoneagent/app/ui/Reference.java" to
                        "package dev.phoneagent.app.ui;\n" +
                        "interface Put { boolean put(android.content.ContentResolver r, String n, String v); }\n" +
                        "class Reference { Put put = android.provider.Settings.Secure::putString; }\n",
                    "dev/phoneagent/app/ui/Table.java" to
                        "package dev.phoneagent.app.ui;\n" +
                        "class Table extends android.provider.Settings.NameValueTable {\n" +
                        "    static void run() { putString(null, null, \"a\", \"b\"); }\n}\n",
                    "dev/phoneagent/app/ui/Reader.java" to
                        "package dev.phoneagent.app.ui;\nimport android.provider.Settings;\n" +
                        "class Reader {\n" +
                        "    String name = \"putString\";\n" +
                        "    static boolean putString(String a) { return a.isEmpty(); }\n" +
                        "    String read() { putString(\"call\"); return Settings.Secure.getString(null, \"a\") +\n" +
                        "        Settings.Global.getInt(null, \"a\", 0); }\n}\n",
                    "dev/phoneagent/privileged/Helper.java" to
                        "package dev.phoneagent.privileged;\n" +
                        "class Helper {\n" +
                        "    Object run(android.content.ContentResolver r) { return r.call(\"a\", \"b\", null, null); }\n}\n",
                )
        val classes = ClassBoundaries.read(listOf(javac(sources)), emptyList()).filter { it.name.startsWith("dev/") }
        assertEquals(
            listOf(
                "dev.phoneagent.app.setup.AndroidSecureSettingsHelper calls android.provider.Settings\$Secure.putInt",
                "dev.phoneagent.app.setup.Other calls android.provider.Settings\$Secure.putString",
                "dev.phoneagent.app.ui.Reference calls android.provider.Settings\$Secure.putString",
                "dev.phoneagent.app.ui.Table calls android.provider.Settings\$NameValueTable.putString",
                "dev.phoneagent.privileged.Helper calls android.content.ContentResolver.call",
            ),
            SettingsWriters.violations(classes, REQUIRED),
        )
    }

    @Test
    fun `the table is the one detekt's secureSettings rule forbids`() {
        val yml = File(checkNotNull(System.getProperty("phoneagent.detektConfig"))).readLines()
        val start = yml.indexOfFirst { it.trim() == "ForbiddenMethodCall/secureSettings:" }
        val block = yml.drop(start + 1).takeWhile { it.startsWith("    ") }
        val forbidden =
            block
                .mapNotNull { Regex("""- value: '([\w.]+)'""").find(it)?.groupValues?.get(1) }
                .map { value ->
                    val owner = value.substringBeforeLast('.').split('.')
                    val outer = owner.indexOfFirst { it.first().isUpperCase() }
                    owner.take(outer + 1).joinToString("/") + owner.drop(outer + 1).joinToString("") { "$$it" } to
                        value.substringAfterLast('.')
                }.toSet()
        val table = SETTINGS_WRITERS.flatMap { (owner, methods) -> methods.map { owner to it } }.toSet()
        assertEquals(18, forbidden.size)
        assertEquals(forbidden, table)
    }

    private fun javac(sources: Map<String, String>): File {
        val src = File(dir, "src")
        for ((path, text) in sources) File(src, path).apply { parentFile.mkdirs() }.writeText(text)
        val out = File(dir, "out").apply { mkdirs() }
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "the tests run on a JDK" }
        val files =
            src
                .walkTopDown()
                .filter { it.isFile }
                .map { it.path }
                .toList()
        assertEquals(0, compiler.run(null, null, null, *(listOf("-d", out.path) + files).toTypedArray()), "javac")
        return out
    }
}

private val REQUIRED = listOf("dev.phoneagent.app", "dev.phoneagent.privileged")

/** The members of the Android SDK the javac sources use, with their real owners and modifiers. */
private val STUBS =
    mapOf(
        "android/content/ContentResolver.java" to
            "package android.content;\npublic abstract class ContentResolver {\n" +
            "    public Object call(String a, String m, String g, Object e) { return null; }\n}\n",
        "android/provider/Settings.java" to
            "package android.provider;\nimport android.content.ContentResolver;\npublic final class Settings {\n" +
            "    public static class NameValueTable {\n" +
            "        protected static boolean putString(ContentResolver r, Object u, String n, String v) {\n" +
            "            return false;\n" +
            "        }\n" +
            "    }\n" +
            "    public static final class Secure extends NameValueTable {\n" +
            "        public static boolean putString(ContentResolver r, String n, String v) { return false; }\n" +
            "        public static boolean putInt(ContentResolver r, String n, int v) { return false; }\n" +
            "        public static String getString(ContentResolver r, String n) { return null; }\n" +
            "    }\n" +
            "    public static final class Global extends NameValueTable {\n" +
            "        public static boolean putInt(ContentResolver r, String n, int v) { return false; }\n" +
            "        public static int getInt(ContentResolver r, String n, int d) { return d; }\n" +
            "    }\n" +
            "    public static final class System extends NameValueTable {\n" +
            "        public static boolean putInt(ContentResolver r, String n, int v) { return false; }\n" +
            "    }\n}\n",
    )

/**
 * A class [name] (internal form) extending [superclass] whose one method calls [owner]'s [method],
 * through an interface method reference when [iface].
 */
private fun caller(
    name: String,
    owner: String,
    method: String,
    superclass: String = "java/lang/Object",
    iface: Boolean = false,
): CompiledClass {
    val bytes =
        ClassFile.of().build(ClassDesc.ofInternalName(name)) { cls ->
            cls.withSuperclass(ClassDesc.ofInternalName(superclass))
            cls.withMethodBody("run", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_STATIC) { code ->
                code.invokestatic(
                    ClassDesc.ofInternalName(owner),
                    method,
                    MethodTypeDesc.of(ConstantDescs.CD_void),
                    iface,
                )
                code.return_()
            }
        }
    return CompiledClass(name, bytes)
}
