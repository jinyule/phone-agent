package dev.phoneagent.core.testing

import dev.phoneagent.core.session.SessionEvent
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where core's main classes are loaded from in these tests: core's jar, which the test fixtures
 * depend on, or its classes directory when a runner puts that on the classpath instead.
 */
fun coreMainClasses(): Path =
    Path.of(
        SessionEvent::class.java.protectionDomain.codeSource.location
            .toURI(),
    )

/** The binary names of core's main classes, wherever they are loaded from. */
fun coreMainClassNames(): List<String> = classNames(coreMainClasses())

/** The binary names of the classes in [location], a classes directory or a jar; META-INF is left out. */
fun classNames(location: Path): List<String> =
    if (Files.isDirectory(location)) {
        classNamesUnder(location)
    } else {
        FileSystems.newFileSystem(location).use { jar -> classNamesUnder(jar.getPath("/")) }
    }

private fun classNamesUnder(root: Path): List<String> =
    Files.walk(root).use { files ->
        files
            .filter { it.toString().endsWith(".class") && !it.startsWith(root.resolve("META-INF")) }
            .map { root.relativize(it).joinToString(".").removeSuffix(".class") }
            .toList()
    }
