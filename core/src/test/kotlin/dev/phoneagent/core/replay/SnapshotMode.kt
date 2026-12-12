package dev.phoneagent.core.replay

import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * How the session replay tests treat the committed fixtures (engineering-baseline §3.2), chosen with
 * `-PsessionSnapshot=` and passed to the test JVM by the `phoneagent.session-replay` convention as
 * the system property [PROPERTY]:
 * - [REPLAY], the default and the only mode CI runs: compare, never write;
 * - [RECORD]: run a recording source and write a new fixture: the authored scenarios, or the
 *   live session [currentLive] names;
 * - [REFRESH]: replay the fixture's model replies, device facts and user input, and rewrite the
 *   product outputs it expects (no key needed).
 */
enum class SnapshotMode(
    val wire: String,
) {
    REPLAY("replay"),
    RECORD("record"),
    REFRESH("refresh"),
    ;

    companion object {
        /** The system property the Gradle convention sets on the test task. */
        const val PROPERTY: String = "phoneagent.sessionSnapshot"

        /** The system property the Gradle convention sets to the fixture directory. */
        const val FIXTURES_PROPERTY: String = "phoneagent.sessionFixtures"

        /**
         * Where the fixtures are: [FIXTURES_PROPERTY], or outside Gradle `src/test/resources/sessions`
         * relative to `:core` (the test task's working directory).
         */
        val fixtures: Path get() =
            System.getProperty(FIXTURES_PROPERTY)?.let(Path::of)
                ?: Path.of("src/test/resources/sessions")

        /**
         * The mode named by [value]; `null` (a run outside Gradle, e.g. from the IDE) is [REPLAY].
         * Any other value fails loudly with [IllegalArgumentException], naming the accepted ones.
         */
        fun parse(value: String?): SnapshotMode =
            if (value == null) {
                REPLAY
            } else {
                requireNotNull(entries.firstOrNull { it.wire == value }) {
                    "$PROPERTY='$value': expected one of ${entries.joinToString { it.wire }}"
                }
            }

        /** The mode of this test JVM. */
        fun current(): SnapshotMode = parse(System.getProperty(PROPERTY))

        /** The system property the Gradle convention sets to `-PliveSession`, made absolute. */
        const val LIVE_SESSION_PROPERTY: String = "phoneagent.liveSession"

        /** The system property the Gradle convention sets to `-PliveName`. */
        const val LIVE_NAME_PROPERTY: String = "phoneagent.liveName"

        /** The system property the Gradle convention sets to the commit `live.json` names ([LiveBuild.commit]). */
        const val LIVE_COMMIT_PROPERTY: String = "phoneagent.liveCommit"

        /**
         * The system property the Gradle convention sets to [LiveBuild.coreChanges]: a whole
         * number, or [UNKNOWN_COMMIT] when the clone does not have the commit.
         */
        const val LIVE_CORE_CHANGES_PROPERTY: String = "phoneagent.liveCoreChanges"

        /**
         * The system property the Gradle convention sets to [LiveBuild.ownersChanges]: a whole
         * number, or [UNKNOWN_COMMIT] when the clone does not have the commit or the checkout one
         * of the files the app's owners come from.
         */
        const val LIVE_OWNERS_CHANGES_PROPERTY: String = "phoneagent.liveOwnersChanges"

        /** [LIVE_CORE_CHANGES_PROPERTY] and [LIVE_OWNERS_CHANGES_PROPERTY] when they are not counted. */
        const val UNKNOWN_COMMIT: String = "unknown"

        /**
         * The live import [session] and [name] ask for in [mode], or `null` when neither is set,
         * with what the convention found about its build ([build], [LiveBuild]), `null` when it
         * found nothing (no `live.json`, or no commit in it). Fails with [IllegalArgumentException]
         * when only one of [session] and [name] is set, when [mode] is not [RECORD], when [name] is
         * not a fixture's name (lower-case letters and digits joined by single hyphens: it names a
         * directory next to the others), when [session] is not a path (a NUL in it, say), when some
         * but not all of [build]'s values are set or any is set without an import, when its changes
         * or owners' changes are neither a whole number nor [UNKNOWN_COMMIT], and when the owners'
         * changes are a number though the changes are [UNKNOWN_COMMIT]; a value is named by its
         * property, never quoted, and the failure has no cause.
         */
        @Suppress("SwallowedException") // InvalidPathException quotes the value.
        fun live(
            mode: SnapshotMode,
            session: String?,
            name: String?,
            build: BuildProperties = BuildProperties(),
        ): LiveImport? {
            val (commit, changes, owners) = build
            require((commit == null) == (changes == null) && (commit == null) == (owners == null)) {
                "$LIVE_COMMIT_PROPERTY, $LIVE_CORE_CHANGES_PROPERTY and $LIVE_OWNERS_CHANGES_PROPERTY go together, " +
                    "got only some"
            }
            if (session == null && name == null) {
                require(commit == null) { "$LIVE_COMMIT_PROPERTY is set without a live import" }
                return null
            }
            require(session != null && name != null) {
                "$LIVE_SESSION_PROPERTY and $LIVE_NAME_PROPERTY go together, got only one"
            }
            require(mode == RECORD) { "$LIVE_SESSION_PROPERTY is for record mode only, this is ${mode.wire}" }
            require(session.isNotBlank()) { "$LIVE_SESSION_PROPERTY is blank" }
            // The values are not quoted: they may be anything, a key too.
            require(name.split('-').all { word -> word.isNotEmpty() && word.all(::fixtureNameChar) }) {
                "$LIVE_NAME_PROPERTY: a fixture's name is lower-case letters and digits joined by hyphens"
            }
            val count = count(LIVE_CORE_CHANGES_PROPERTY, changes)
            val ownersCount = count(LIVE_OWNERS_CHANGES_PROPERTY, owners)
            require(count != null || ownersCount == null) {
                "$LIVE_OWNERS_CHANGES_PROPERTY: expected $UNKNOWN_COMMIT when $LIVE_CORE_CHANGES_PROPERTY is"
            }
            val path =
                try {
                    Path.of(session)
                } catch (invalid: InvalidPathException) {
                    throw IllegalArgumentException("$LIVE_SESSION_PROPERTY is not a path")
                }
            return LiveImport(path, name, commit?.let { LiveBuild(it, count, ownersCount) })
        }

        /** [value] of [property] as a count, `null` when it is not set or [UNKNOWN_COMMIT]. */
        private fun count(
            property: String,
            value: String?,
        ): Int? {
            val count = value?.takeUnless { it == UNKNOWN_COMMIT }?.toIntOrNull()
            require(value == null || value == UNKNOWN_COMMIT || (count != null && count >= 0)) {
                "$property: expected a whole number or $UNKNOWN_COMMIT"
            }
            return count
        }

        /**
         * The live import of this test JVM, if any ([live]): the mode and each live property as
         * [property] gives it, the JVM's system properties unless a test gives others.
         */
        fun currentLive(property: (String) -> String? = System::getProperty): LiveImport? =
            live(
                parse(property(PROPERTY)),
                property(LIVE_SESSION_PROPERTY),
                property(LIVE_NAME_PROPERTY),
                BuildProperties(
                    property(LIVE_COMMIT_PROPERTY),
                    property(LIVE_CORE_CHANGES_PROPERTY),
                    property(LIVE_OWNERS_CHANGES_PROPERTY),
                ),
            )
    }
}

/**
 * The values of what the Gradle convention found about a live import's build, as it sets them, each
 * `null` when not set ([SnapshotMode.live]).
 *
 * @property commit [SnapshotMode.LIVE_COMMIT_PROPERTY].
 * @property changes [SnapshotMode.LIVE_CORE_CHANGES_PROPERTY].
 * @property owners [SnapshotMode.LIVE_OWNERS_CHANGES_PROPERTY].
 */
data class BuildProperties(
    val commit: String? = null,
    val changes: String? = null,
    val owners: String? = null,
)

/** A letter or digit of a fixture's name, ASCII only, as the Gradle convention checks it. */
private fun fixtureNameChar(char: Char): Boolean = char in 'a'..'z' || char in '0'..'9'

/**
 * A live session to import in record mode instead of the authored scenarios.
 *
 * @property session the directory pulled from the phone ([LiveLogSource.load]).
 * @property name the fixture directory to record it into.
 * @property build what the Gradle convention found about the phone's build, `null` when nothing.
 */
data class LiveImport(
    val session: Path,
    val name: String,
    val build: LiveBuild? = null,
)
