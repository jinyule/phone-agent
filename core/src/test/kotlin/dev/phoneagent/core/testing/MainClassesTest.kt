package dev.phoneagent.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

class MainClassesTest {
    @Test
    fun `a jar and a classes directory give the same names, without META-INF`(
        @TempDir temp: Path,
    ) {
        val classes = temp.resolve("classes")
        for (name in ENTRIES) {
            Files.createDirectories(classes.resolve(name).parent)
            Files.writeString(classes.resolve(name), "")
        }
        val jar = temp.resolve("classes.jar")
        FileSystems.newFileSystem(jar, mapOf("create" to "true")).use { zip ->
            for (name in ENTRIES) {
                Files.createDirectories(zip.getPath("/", name).parent)
                Files.copy(classes.resolve(name), zip.getPath("/", name))
            }
        }

        val expected = listOf("dev.phoneagent.core.B", "dev.phoneagent.core.x.A")
        assertEquals(expected, classNames(classes).sorted())
        assertEquals(expected, classNames(jar).sorted())
    }

    @Test
    fun `core's classes are found where these tests load them from`() {
        val names = coreMainClassNames()
        assertTrue("dev.phoneagent.core.session.SessionEvent" in names, "${coreMainClasses()}: ${names.size} classes")
    }
}

private val ENTRIES =
    listOf("dev/phoneagent/core/x/A.class", "dev/phoneagent/core/B.class", "META-INF/C.class", "a.txt")
