package dev.phoneagent.core.replay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class SnapshotModeTest {
    @Test
    fun `no property means replay`() {
        assertEquals(SnapshotMode.REPLAY, SnapshotMode.parse(null))
    }

    @Test
    fun `each mode is read by its name`() {
        assertEquals(SnapshotMode.entries, SnapshotMode.entries.map { SnapshotMode.parse(it.wire) })
    }

    @Test
    fun `another value fails and lists the modes`() {
        val failure = assertThrows<IllegalArgumentException> { SnapshotMode.parse("Replay") }
        assertTrue("replay, record, refresh" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `an empty value fails`() {
        assertThrows<IllegalArgumentException> { SnapshotMode.parse("") }
    }

    /** Without the `phoneagent.session-replay` convention on `:core`, every mode would silently replay. */
    @Test
    fun `under Gradle the test JVM gets a mode and core's fixture directory`() {
        assumeTrue(System.getProperty(GRADLE_WORKER) != null, "not run by Gradle")
        assertNotNull(System.getProperty(SnapshotMode.PROPERTY), SnapshotMode.PROPERTY)
        assertEquals(Path.of("src/test/resources/sessions").toAbsolutePath(), SnapshotMode.fixtures)
    }

    @Test
    fun `the current mode is the one the property names`() {
        val passed = System.getProperty(SnapshotMode.PROPERTY)
        assertEquals(
            passed?.let { value ->
                SnapshotMode.entries.single { it.wire == value }
            } ?: SnapshotMode.REPLAY,
            SnapshotMode.current(),
        )
    }

    @Test
    fun `no live properties import nothing, in any mode`() {
        assertEquals(SnapshotMode.entries.map { null }, SnapshotMode.entries.map { SnapshotMode.live(it, null, null) })
    }

    @Test
    fun `a live import in record mode names the directory and the fixture`() {
        val names = listOf("web-cart-2", "a", "x1", "2026")
        assertEquals(
            names.map { LiveImport(Path.of("/pulled/r2"), it) },
            names.map { SnapshotMode.live(SnapshotMode.RECORD, "/pulled/r2", it) },
        )
    }

    @Test
    fun `a live import half given, outside record mode or badly named fails loudly`() {
        val record = SnapshotMode.RECORD
        val cells =
            listOf(
                "go together, got only one" to { SnapshotMode.live(record, "/pulled", null) },
                "go together, got only one" to { SnapshotMode.live(record, null, "web-cart") },
                "record mode only, this is replay" to { SnapshotMode.live(SnapshotMode.REPLAY, "/pulled", "web-cart") },
                "record mode only, this is refresh" to
                    { SnapshotMode.live(SnapshotMode.REFRESH, "/pulled", "web-cart") },
                "phoneagent.liveSession is blank" to { SnapshotMode.live(record, " ", "web-cart") },
            ) +
                listOf("Web-cart", "web_cart", "web--cart", "-web", "web-", "../web", "", "web-٣", "ｗeb").map { name ->
                    "phoneagent.liveName='$name': a fixture's name is lower-case" to {
                        SnapshotMode.live(record, "/pulled", name)
                    }
                }
        val missed =
            cells
                .map { (want, cell) -> want to failure(cell) }
                .filter { (want, got) -> want !in got }
        assertEquals(emptyList<Pair<String, String>>(), missed)
    }

    @Test
    fun `the current live import is the one the properties name`() {
        val (session, name) =
            System.getProperty(SnapshotMode.LIVE_SESSION_PROPERTY) to
                System.getProperty(SnapshotMode.LIVE_NAME_PROPERTY)
        assertEquals(SnapshotMode.live(SnapshotMode.current(), session, name), SnapshotMode.currentLive())
    }

    /** The message [block] failed with, or `"no failure"`. */
    private fun failure(block: () -> LiveImport?): String =
        try {
            block().let { "no failure: $it" }
        } catch (refused: IllegalArgumentException) {
            // What the cell checks.
            refused.message.orEmpty()
        }

    private companion object {
        /** Set by Gradle in every test worker JVM. */
        const val GRADLE_WORKER = "org.gradle.test.worker"
    }
}
