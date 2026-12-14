package dev.phoneagent.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The app's names (`app_name`, `accessibility_service_label`), which its policy recognizes itself
 * by, are defined in `values/` and in the directories of the languages `productConfig` reads them
 * in (`NAME_LOCALES` in `AppTasks.kt`: English, simplified Chinese) only. `productConfig` reads
 * them in the phone's configuration with the language set; the tests that pin what it gives to
 * core's constants read them in the default one. A definition under another qualifier (night mode,
 * an API level, a screen size) would give the phone, in that configuration, names neither those
 * tests nor a live import see.
 *
 * It reads every module's source sets' `values*` directories (`<module>/src/<set>/res/`), which
 * are inputs of the app's unit test tasks. Resources of a dependency's AAR are not read.
 */
class OwnNamesResourcesTest {
    @Test
    fun `the app's names are defined for its languages only`() {
        val root = File("..").canonicalFile
        val found = definitions(root)
        assertEquals(
            "the app's names where productConfig's pins read them",
            listOf(
                "app/src/main/res/values-zh-rCN/strings.xml: accessibility_service_label",
                "app/src/main/res/values/strings.xml: accessibility_service_label",
                "app/src/main/res/values/strings.xml: app_name",
            ),
            found.filter { it.substringBefore(":").substringBeforeLast("/").substringAfterLast("/") in LANGUAGES },
        )
        assertEquals("a name defined under a qualifier other than a language", emptyList<String>(), outside(found))
    }

    @Test
    fun `the rule sees a name under another qualifier`() {
        val root = File("src/test/resources/architecture/names")
        assertEquals(
            listOf(
                "lib/src/main/res/values-night/strings.xml: accessibility_service_label",
                "lib/src/release/res/values-v36/names.xml: app_name",
            ),
            outside(definitions(root)),
        )
    }
}

/** Each definition of one of the app's names under [root], in `<module>/src/<set>/res/values*`: path and name. */
private fun definitions(root: File): List<String> =
    root
        .listFiles()
        .orEmpty()
        .flatMap { module -> File(module, "src").listFiles().orEmpty().toList() }
        .flatMap { set -> File(set, "res").listFiles().orEmpty().filter { it.name.startsWith("values") } }
        .flatMap { dir -> dir.listFiles().orEmpty().filter { it.name.endsWith(".xml") } }
        .flatMap { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            NAME.findAll(file.readText()).map { "$path: ${it.groupValues[1]}" }
        }.sorted()

/** The definitions of [found] in a directory other than [LANGUAGES]'. */
private fun outside(found: List<String>): List<String> =
    found.filter { it.substringBefore(":").substringBeforeLast("/").substringAfterLast("/") !in LANGUAGES }

/** `values/` and the directories of `NAME_LOCALES`. */
private val LANGUAGES = setOf("values", "values-en", "values-zh-rCN")

/** A resource named one of the app's names, a string or an item. */
private val NAME = Regex("name\\s*=\\s*\"(app_name|accessibility_service_label)\"")
