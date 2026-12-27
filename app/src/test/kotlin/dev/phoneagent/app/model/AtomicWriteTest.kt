package dev.phoneagent.app.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** A file replaced as a whole, its directory synced after. */
class AtomicWriteTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val dir by lazy { File(temp.root, "kept") }
    private val file by lazy { File(dir, "a.json") }

    @Test
    fun aFileIsMadeWithItsDirectoryAndReplacedLeavingNothingElse() {
        writeAtomically(file, byteArrayOf(1, 2))
        writeAtomically(file, byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3), file.readBytes())
        assertEquals(listOf("a.json"), dir.list()?.toList())
    }

    @Test
    fun aDirectoryThatCannotBeSyncedFailsTheWriteWithTheNewContentInPlace() {
        writeAtomically(file, byteArrayOf(1))
        // Files are still made and moved in it, but it cannot be opened, so it cannot be synced.
        assertTrue(dir.setReadable(false))
        try {
            assumeFalse("the superuser opens it all the same", dir.canRead())
            assertThrows(IOException::class.java) { writeAtomically(file, byteArrayOf(2)) }
            assertArrayEquals(byteArrayOf(2), file.readBytes())
        } finally {
            assertTrue(dir.setReadable(true))
        }
        assertFalse("nothing left next to it", File(dir, "a.json$TEMP_SUFFIX").exists())
    }
}
