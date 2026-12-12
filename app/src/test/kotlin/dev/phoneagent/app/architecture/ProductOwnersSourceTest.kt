package dev.phoneagent.app.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app's own packages and labels, which its policy recognizes itself by, are what
 * `productConfig` builds and nothing else: core's tests take them for the phone's
 * (`PRODUCT_OWN_PACKAGES`, `PRODUCT_OWN_LABELS`, which `AppTasksTest` pins `productConfig` to), and
 * a live import compares only the files `productConfig` reads them from with the phone's build
 * (`LiveBuildSource.OWNERS` in build-logic). A config with other owners, given to a task by a call
 * site, would judge the phone's screens with names neither of them sees.
 *
 * So in the app's production code (its `main`, `debug` and `release` sources) every use of these
 * names is one of those listed here, by file: `productConfig` and `ProductConfig` named,
 * `ownPackages` and `ownLabels` named (a copy setting them, a read to build others), a `copy` call
 * whose first argument is not named, with a dot before it or none, which could set them by
 * position, and `::copy`; `assemble` and `assembleClient` named, which a task's config is given to.
 * A use is a name in a file's code: its text with comments dropped ([withoutComments]) and
 * backticks too; strings count. A new use fails the test: when it gives a task the owners
 * `productConfig` builds, list it here; when it gives others, the constants, the pins and `OWNERS`
 * have to follow it first. `productConfig` takes the context only: an argument more could change
 * what it gives one caller.
 *
 * The rule reads names, not resolved types, so it can be got round (a wrapper in another module, a
 * typealias, a config built by reflection); it is a second line behind review. The two places that
 * give a task its config today are pinned by what they give (`AppTasksTest`,
 * `AppClientLauncherTest`). The sources it reads are not inputs of the test
 * task, but a change to their code changes the classes the task runs against, so it runs again; a
 * change to a comment alone does not, and the rule drops comments.
 */
class ProductOwnersSourceTest {
    @Test
    fun `only productConfig gives the app's own packages and labels in production code`() {
        val files = Konsist.scopeFromProduction("app").files
        assertTrue("found only ${files.size} files", files.size > 50)
        assertEquals(
            "a new use of the app's owners: see ProductOwnersSourceTest",
            mapOf(
                "debug/kotlin/dev/phoneagent/app/debug/SelfCheckAnalyzer.kt" to mapOf(CALL to 2, ASSEMBLE to 2),
                // `copy` is the frame source's own function, a bitmap of an image.
                "main/kotlin/dev/phoneagent/app/adapters/screen/FrameSource.kt" to mapOf(POSITIONAL_COPY to 1),
                "main/kotlin/dev/phoneagent/app/server/AppClientLauncher.kt" to
                    mapOf(CALL to 2, TYPE to 2, ASSEMBLE_CLIENT to 2),
                // `Bitmap.copy`.
                "main/kotlin/dev/phoneagent/app/service/Screenshots.kt" to mapOf(POSITIONAL_COPY to 1),
                "main/kotlin/dev/phoneagent/app/task/AppTasks.kt" to
                    mapOf(CALL to 2, TYPE to 5, PACKAGES to 1, LABELS to 1, ASSEMBLE to 2),
            ),
            uses(files, "app/src/"),
        )
        assertEquals(listOf(listOf("context")), parametersOfProductConfig(files))
    }

    @Test
    fun `the rule sees each kind of use`() {
        val root = "app/src/test/resources/architecture/owners/"
        val files = Konsist.scopeFromDirectory(root).files
        assertEquals(
            mapOf(
                "server/Bypassed.kt" to mapOf(CALL to 2, ASSEMBLE_CLIENT to 2),
                "server/LabelAdded.kt" to mapOf(CALL to 2, LABELS to 2),
                "task/Backticks.kt" to mapOf(CALL to 1, PACKAGES to 1),
                "task/MoreParameters.kt" to mapOf(CALL to 1, TYPE to 3),
                "task/NoDot.kt" to mapOf(CALL to 1, POSITIONAL_COPY to 1),
                "task/Positional.kt" to mapOf(CALL to 1, POSITIONAL_COPY to 1),
                "task/Reference.kt" to mapOf(CALL to 1, COPY_REFERENCE to 1),
                "ui/Built.kt" to mapOf(TYPE to 2),
            ),
            uses(files, root),
        )
        assertEquals(listOf(listOf("context", "more")), parametersOfProductConfig(files))
    }
}

/** For each file of [files] with a use, by its path after [root]: how many of each kind. */
private fun uses(
    files: List<KoFileDeclaration>,
    root: String,
): Map<String, Map<String, Int>> =
    files
        .associate { file ->
            val code = withoutComments(file.text).replace("`", "")
            file.path.substringAfter(root) to
                USES.mapValues { (_, use) -> use.findAll(code).count() }.filterValues { it > 0 }
        }.filterValues { it.isNotEmpty() }
        .toSortedMap()

/** The parameters' names of each function of [files] named `productConfig`. */
private fun parametersOfProductConfig(files: List<KoFileDeclaration>): List<List<String>> =
    files
        .flatMap { it.functions(includeNested = true, includeLocal = true) }
        .filter { it.name == CALL }
        .map { function -> function.parameters.map { it.name } }

private const val CALL = "productConfig"
private const val TYPE = "ProductConfig"
private const val PACKAGES = "ownPackages"
private const val LABELS = "ownLabels"
private const val POSITIONAL_COPY = "copy, first argument not named"
private const val COPY_REFERENCE = "::copy"
private const val ASSEMBLE = "assemble"
private const val ASSEMBLE_CLIENT = "assembleClient"

private val USES =
    mapOf(
        CALL to Regex("\\bproductConfig\\b"),
        TYPE to Regex("\\bProductConfig\\b"),
        PACKAGES to Regex("\\bownPackages\\b"),
        LABELS to Regex("\\bownLabels\\b"),
        // `copy(`, a dot before it or none, then an argument that is not `name =` (nor `name ==`, a
        // comparison); the white space before it taken whole, so it is looked at where it starts.
        POSITIONAL_COPY to Regex("\\bcopy\\s*\\(\\s*+(?!\\))(?![A-Za-z_][A-Za-z0-9_]*\\s*=(?!=))"),
        COPY_REFERENCE to Regex("::\\s*copy\\b"),
        ASSEMBLE to Regex("\\bassemble\\b"),
        ASSEMBLE_CLIENT to Regex("\\bassembleClient\\b"),
    )
