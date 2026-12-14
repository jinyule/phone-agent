package dev.phoneagent.core.replay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
                NAMES.map { name ->
                    "phoneagent.liveName: a fixture's name is lower-case" to {
                        SnapshotMode.live(record, "/pulled", name)
                    }
                }
        val missed =
            cells
                .map { (want, cell) -> want to failure(cell) }
                .filter { (want, got) -> want !in got || "marker" in got }
        assertEquals(emptyList<Pair<String, String>>(), missed)
    }

    @Test
    fun `a live session that is not a path is refused by its property, never quoted and with no cause`() {
        val failure =
            assertThrows<IllegalArgumentException> {
                SnapshotMode.live(SnapshotMode.RECORD, MARKED + Char(0) + "/later", "web-cart")
            }
        assertEquals("phoneagent.liveSession is not a path", failure.message)
        assertNull(failure.cause)
    }

    @Test
    fun `the current live import is the one the properties name`() {
        val (session, name) =
            System.getProperty(SnapshotMode.LIVE_SESSION_PROPERTY) to
                System.getProperty(SnapshotMode.LIVE_NAME_PROPERTY)
        val (commit, changes) =
            System.getProperty(SnapshotMode.LIVE_COMMIT_PROPERTY) to
                System.getProperty(SnapshotMode.LIVE_CORE_CHANGES_PROPERTY)
        val owners = System.getProperty(SnapshotMode.LIVE_OWNERS_CHANGES_PROPERTY)
        assertEquals(
            SnapshotMode.live(SnapshotMode.current(), session, name, BuildProperties(commit, changes, owners)),
            SnapshotMode.currentLive(),
        )
    }

    @Test
    fun `the current live import reads the JVM's system properties when given no reader`() {
        val commit = "d".repeat(40)
        val set =
            mapOf(
                SnapshotMode.PROPERTY to SnapshotMode.RECORD.wire,
                SnapshotMode.LIVE_SESSION_PROPERTY to "/pulled/from-the-jvm",
                SnapshotMode.LIVE_NAME_PROPERTY to "jvm-cart",
                SnapshotMode.LIVE_COMMIT_PROPERTY to commit,
                SnapshotMode.LIVE_CORE_CHANGES_PROPERTY to "4",
                SnapshotMode.LIVE_OWNERS_CHANGES_PROPERTY to "6",
            )
        val before = set.keys.associateWith { System.getProperty(it) }
        val got =
            try {
                set.forEach { (key, value) -> System.setProperty(key, value) }
                SnapshotMode.currentLive()
            } finally {
                before.forEach { (key, value) ->
                    if (value == null) System.clearProperty(key) else System.setProperty(key, value)
                }
            }
        assertEquals(LiveImport(Path.of("/pulled/from-the-jvm"), "jvm-cart", LiveBuild(commit, 4, 6)), got)
    }

    @Test
    fun `the current live import reads each property the convention sets`() {
        val commit = "c".repeat(40)
        val set =
            mapOf(
                SnapshotMode.PROPERTY to SnapshotMode.RECORD.wire,
                SnapshotMode.LIVE_SESSION_PROPERTY to "/pulled/run",
                SnapshotMode.LIVE_NAME_PROPERTY to "web-cart",
                SnapshotMode.LIVE_COMMIT_PROPERTY to commit,
            )
        val cells =
            mapOf(
                "three and seven" to (("3" to "7") to LiveBuild(commit, 3, 7)),
                "none" to (("0" to "0") to LiveBuild(commit, 0, 0)),
                "owners only" to (("0" to "2") to LiveBuild(commit, 0, 2)),
                "owners unknown" to (("5" to "unknown") to LiveBuild(commit, 5, null)),
                "both unknown" to (("unknown" to "unknown") to LiveBuild(commit, null, null)),
            )
        val got =
            cells.mapValues { (_, cell) ->
                val (counts, _) = cell
                val properties =
                    set +
                        mapOf(
                            SnapshotMode.LIVE_CORE_CHANGES_PROPERTY to counts.first,
                            SnapshotMode.LIVE_OWNERS_CHANGES_PROPERTY to counts.second,
                        )
                SnapshotMode.currentLive(properties::get)
            }
        assertEquals(
            cells.mapValues { (_, cell) -> LiveImport(Path.of("/pulled/run"), "web-cart", cell.second) },
            got,
        )
    }

    @Test
    fun `a live import carries what the convention found about its build`() {
        val record = SnapshotMode.RECORD
        val cells =
            mapOf(
                "nothing found" to (null to SnapshotMode.live(record, "/pulled", "web-cart")),
                "the same core and owners" to
                    (
                        LiveBuild(COMMIT, 0, 0) to
                            SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, "0", "0"))
                    ),
                "three files differ" to
                    (
                        LiveBuild(COMMIT, 3, 0) to
                            SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, "3", "0"))
                    ),
                "two files the owners come from differ" to
                    (
                        LiveBuild(COMMIT, 0, 2) to
                            SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, "0", "2"))
                    ),
                "a file the owners come from not in the checkout" to
                    (
                        LiveBuild(COMMIT, 0, null) to
                            SnapshotMode.live(
                                record,
                                "/pulled",
                                "web-cart",
                                BuildProperties(COMMIT, "0", SnapshotMode.UNKNOWN_COMMIT),
                            )
                    ),
                "an unknown commit" to
                    (
                        LiveBuild(COMMIT, null, null) to
                            SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, UNKNOWN, UNKNOWN))
                    ),
            )
        assertEquals(cells.mapValues { it.value.first }, cells.mapValues { it.value.second?.build })
    }

    @Test
    fun `a build half given, without an import or with a count that is not one fails loudly`() {
        val record = SnapshotMode.RECORD
        val together =
            "phoneagent.liveCommit, phoneagent.liveCoreChanges and phoneagent.liveOwnersChanges go together, " +
                "got only some"
        val count = "phoneagent.liveCoreChanges: expected a whole number or unknown"
        val ownersCount = "phoneagent.liveOwnersChanges: expected a whole number or unknown"
        val cells =
            listOf(
                together to { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, null)) },
                together to { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, "0")) },
                together to { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, null, "0")) },
                together to { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(null, "0", "0")) },
                together to { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(null, null, "0")) },
                together to { SnapshotMode.live(record, null, null, BuildProperties(COMMIT, null)) },
                "phoneagent.liveCommit is set without a live import" to
                    { SnapshotMode.live(record, null, null, BuildProperties(COMMIT, "0", "0")) },
                "phoneagent.liveOwnersChanges: expected unknown when phoneagent.liveCoreChanges is" to
                    { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, UNKNOWN, "0")) },
            ) +
                listOf("-1", "", "x", "1.5", "Unknown", MARKED).flatMap { value ->
                    listOf(
                        count to
                            { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, value, "0")) },
                        ownersCount to
                            { SnapshotMode.live(record, "/pulled", "web-cart", BuildProperties(COMMIT, "0", value)) },
                    )
                }
        val missed =
            cells
                .map { (want, cell) -> want to failure(cell) }
                .filter { (want, got) -> want !in got || "marker" in got }
        assertEquals(emptyList<Pair<String, String>>(), missed)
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

        const val COMMIT = "0123456789abcdef0123456789abcdef01234567"
        const val UNKNOWN = SnapshotMode.UNKNOWN_COMMIT

        /** A value of a property, which a refusal does not quote (it may be anything, a key too). */
        const val MARKED = "synthetic_marker_qz"

        /** Names that are no fixture's name. */
        val NAMES = listOf("Web-cart", "web_cart", "web--cart", "-web", "web-", "../web", "", "web-٣", "ｗeb", MARKED)
    }
}
