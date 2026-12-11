package dev.phoneagent.app.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * In the app's production code, only `dev.phoneagent.app.server` and its subpackages use
 * `dev.phoneagent.core.protocol` (the MCP server, its HTTP layer `http` included). The rest of the
 * app reaches the computer's tasks through interfaces of its own that `app.server` implements, so
 * nothing else depends on what the computer sees on the wire. Tests may use the protocol's types.
 *
 * A use is a `dev.phoneagent.core.protocol` name anywhere in a file's code, imports included: its
 * text with comments dropped ([withoutComments]) and backticks too, the dots of a name split over
 * lines joined. Strings count: a mention in one is taken as a use (a class loaded by name), which
 * errs on the side of a false alarm. A file without a package declaration is a violation: it cannot
 * be placed.
 *
 * The rule reads names, not resolved types, so it can be got round, by a typealias in `app.server`
 * or a name built at run time. It is a second line: what `app.server` hands the rest of the app is
 * reviewed with it.
 */
class ProtocolBoundaryTest {
    @Test
    fun `only app server uses core protocol in production code`() {
        val files = Konsist.scopeFromProduction("app").files
        assertTrue("found only ${files.size} files", files.size > 50)
        val users = files.filter { usesProtocol(it) }.map { it.packagee?.name }
        assertTrue("no file uses core.protocol, so the rule checks nothing: $users", SERVER in users)
        assertEquals(emptyList<String>(), violations(files, "app/src/"))
    }

    @Test
    fun `the rule rejects each kind of counterexample`() {
        val root = "app/src/test/resources/architecture/counterexample/"
        assertEquals(
            listOf(
                "NoPackage.kt: no package declaration",
                "Root.kt: dev.phoneagent.app must not use core.protocol",
                "server2/Lookalike.kt: dev.phoneagent.app.server2 must not use core.protocol",
                "service/Wildcard.kt: dev.phoneagent.app.service must not use core.protocol",
                "task/Backticks.kt: dev.phoneagent.app.task must not use core.protocol",
                "task/ByName.kt: dev.phoneagent.app.task must not use core.protocol",
                "task/CommentInImport.kt: dev.phoneagent.app.task must not use core.protocol",
                "task/Imports.kt: dev.phoneagent.app.task must not use core.protocol",
                "task/Qualified.kt: dev.phoneagent.app.task must not use core.protocol",
                "task/SplitName.kt: dev.phoneagent.app.task must not use core.protocol",
                "task/UrlBeforeName.kt: dev.phoneagent.app.task must not use core.protocol",
                "ui/ImportsHttp.kt: dev.phoneagent.app.ui must not use core.protocol",
            ),
            violations(Konsist.scopeFromDirectory(root).files, root),
        )
    }
}

private fun violations(
    files: List<KoFileDeclaration>,
    root: String,
): List<String> =
    files
        .mapNotNull { file ->
            val path = file.path.substringAfter(root)
            val pkg = file.packagee?.name ?: return@mapNotNull "$path: no package declaration"
            "$path: $pkg must not use core.protocol".takeIf { !mayUseProtocol(pkg) && usesProtocol(file) }
        }.sorted()

private fun mayUseProtocol(pkg: String): Boolean = pkg == SERVER || pkg.startsWith("$SERVER.")

private fun usesProtocol(file: KoFileDeclaration): Boolean {
    val code = withoutComments(file.text).replace("`", "").replace(DOT, ".")
    return PROTOCOL.containsMatchIn(code)
}

private const val SERVER = "dev.phoneagent.app.server"
private val PROTOCOL = Regex("dev\\.phoneagent\\.core\\.protocol\\b")

/** A dot with the white space around it, so a name split over lines reads as one. */
private val DOT = Regex("\\s*\\.\\s*(?=[A-Za-z_])")
