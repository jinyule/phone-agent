package dev.phoneagent.eval.harness

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A pulled log's tar: its files below the session directory, and nothing that could leave it. */
class TarFilesTest {
    @Test
    fun `the files below the top are read by their path under it, a long name too`() {
        val blob = "blobs/" + "a".repeat(LONG) + ".png"
        val archive =
            tar(
                entry("$TOP/", DIRECTORY),
                entry("$TOP/session.jsonl", data = "{\"a\":1}\n".toByteArray()),
                entry("$TOP/blobs/", DIRECTORY),
                longName("$TOP/$blob"),
                entry("$TOP/$blob".take(NAME), data = ByteArray(BLOCK + 1) { 7 }),
            )
        val files = tarFiles(archive, TOP, "the session")
        assertEquals(listOf("session.jsonl", blob), files.keys.toList())
        assertEquals("{\"a\":1}\n", files.getValue("session.jsonl").decodeToString())
        assertArrayEquals(ByteArray(BLOCK + 1) { 7 }, files.getValue(blob))
    }

    @Test
    fun `a POSIX prefix is part of the name, a GNU header's is not`() {
        val posix = tar(entry("session.jsonl", prefix = TOP, data = byteArrayOf(1)))
        assertEquals(setOf("session.jsonl"), tarFiles(posix, TOP, "the session").keys)
        val gnu = tar(entry("$TOP/session.jsonl", prefix = "00000000000", magic = GNU_MAGIC, data = byteArrayOf(1)))
        assertEquals(setOf("session.jsonl"), tarFiles(gnu, TOP, "the session").keys)
    }

    @Test
    fun `links, paths outside the top, a file named twice, a bad checksum and a cut archive are refused`() {
        val refused =
            mapOf(
                "a symbolic link" to tar(entry("$TOP/x", SYMLINK)),
                "a hard link" to tar(entry("$TOP/x", HARD_LINK)),
                "another directory" to tar(entry("sessions/other/session.jsonl")),
                "the top's parent" to tar(entry("$TOP/../other/session.jsonl")),
                "an absolute path" to tar(entry("/$TOP/session.jsonl")),
                "an empty part" to tar(entry("$TOP//session.jsonl")),
                "a directory outside" to tar(entry("sessions/other/", DIRECTORY)),
                "a file twice" to tar(entry("$TOP/a"), entry("$TOP/a")),
                "a bad checksum" to tar(entry("$TOP/a")).also { it[0] = 'x'.code.toByte() },
                "a cut archive" to tar(entry("$TOP/a", data = ByteArray(BLOCK))).copyOf(BLOCK + 10),
                "no end" to entry("$TOP/a"),
                "a size that is not octal" to tar(entry("$TOP/a", size = "9")),
            )
        for ((case, archive) in refused) {
            val failure = assertThrows<HarnessException>(case) { tarFiles(archive, TOP, "the session") }
            assertTrue(
                failure.message.orEmpty().startsWith("the tar of the session is not what the phone's tar writes"),
                case,
            )
        }
    }

    private companion object {
        const val TOP = "sessions/s-1"
        const val BLOCK = TAR_BLOCK
        const val LONG = 120
        const val NAME = TAR_NAME
        const val DIRECTORY = '5'
        const val SYMLINK = '2'
        const val HARD_LINK = '1'
    }
}
