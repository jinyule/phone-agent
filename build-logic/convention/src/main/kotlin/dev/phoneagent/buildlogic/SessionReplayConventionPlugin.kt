package dev.phoneagent.buildlogic

import org.gradle.api.InvalidUserDataException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.process.CommandLineArgumentProvider
import java.io.File
import java.nio.file.InvalidPathException

/**
 * How the session replay tests treat the committed fixtures (engineering-baseline §3.2), chosen
 * with `-PsessionSnapshot=<mode>`.
 */
enum class SessionSnapshotMode(
    val wire: String,
) {
    /** The default and the only mode CI runs: compare, never write. */
    REPLAY("replay"),

    /** Run a recording source and write a new fixture. */
    RECORD("record"),

    /** Replay the recorded model replies, device facts and input; rewrite the expected outputs. */
    REFRESH("refresh"),
    ;

    /** Whether this mode writes into `src/` (so the test task must neither be cached nor skipped). */
    val writes: Boolean get() = this != REPLAY

    companion object {
        /** The Gradle property. */
        const val PROPERTY: String = "sessionSnapshot"

        /**
         * The mode named by [value] (`null`: the property is not set, [REPLAY]). An unknown value
         * fails, naming the accepted ones; on CI ([ci]) any mode but [REPLAY] fails, since the
         * others write fixtures. Both fail with [InvalidUserDataException], at configuration.
         */
        fun parse(
            value: String?,
            ci: Boolean,
        ): SessionSnapshotMode {
            val mode =
                if (value == null) {
                    REPLAY
                } else {
                    entries.firstOrNull { it.wire == value }
                        ?: throw InvalidUserDataException(
                            "-P$PROPERTY=$value: expected one of ${entries.joinToString { it.wire }}",
                        )
                }
            if (ci && mode.writes) {
                throw InvalidUserDataException(
                    "-P$PROPERTY=$value on CI: CI only replays; record and refresh write fixtures",
                )
            }
            return mode
        }

        /** Whether the `CI` environment variable says this is a CI run. */
        fun isCi(variable: String?): Boolean = variable.equals("true", ignoreCase = true)
    }
}

/**
 * A pulled phone log to import as a live fixture in record mode:
 * `-PliveSession=<directory> -PliveName=<fixture name>`.
 *
 * @property session the directory, absolute.
 * @property name the fixture directory it is installed as.
 */
data class LiveImport(
    val session: File,
    val name: String,
) {
    companion object {
        /** The Gradle property naming the directory. */
        const val SESSION_PROPERTY: String = "liveSession"

        /** The Gradle property naming the fixture. */
        const val NAME_PROPERTY: String = "liveName"

        /** A fixture directory's name: lower-case words of letters and digits, joined by single hyphens. */
        private val NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")

        /**
         * The import [session] and [name] ask for, or `null` when neither is set; [session] is
         * relative to [root] (the repository root) unless absolute. Fails with
         * [InvalidUserDataException], at configuration, when only one of them is set, the
         * directory is blank or not a path (a NUL in it, say), the name is not a fixture
         * directory's name, or [mode] is not [SessionSnapshotMode.RECORD] (only record writes a new
         * fixture). Neither value is quoted, and the failure has no cause.
         */
        fun parse(
            session: String?,
            name: String?,
            mode: SessionSnapshotMode,
            root: File,
        ): LiveImport? {
            if (session == null && name == null) return null
            if (session == null || name == null) {
                throw InvalidUserDataException(
                    "-P$SESSION_PROPERTY and -P$NAME_PROPERTY go together: a live import needs the directory and " +
                        "the fixture's name",
                )
            }
            if (mode != SessionSnapshotMode.RECORD) {
                throw InvalidUserDataException(
                    "-P$SESSION_PROPERTY imports a live session in record mode only: add " +
                        "-P${SessionSnapshotMode.PROPERTY}=${SessionSnapshotMode.RECORD.wire}",
                )
            }
            if (session.isBlank()) throw InvalidUserDataException("-P$SESSION_PROPERTY is blank")
            if (!NAME.matches(name)) {
                // Not quoted: it may be anything, a key too.
                throw InvalidUserDataException(
                    "-P$NAME_PROPERTY: a fixture's name is lower-case letters and digits joined by hyphens",
                )
            }
            val given = File(session)
            val dir = if (given.isAbsolute) given else File(root, session)
            try {
                dir.toPath()
            } catch (invalid: InvalidPathException) {
                // Its message quotes the value, which may be anything, a key too.
                throw InvalidUserDataException("-P$SESSION_PROPERTY is not a path")
            }
            return LiveImport(dir.absoluteFile.normalize(), name)
        }
    }
}

/**
 * `:core` only: passes the session snapshot mode ([SessionSnapshotMode]) and the fixture directory
 * to the `test` task as the system properties `phoneagent.sessionSnapshot` and
 * `phoneagent.sessionFixtures`, with the fixtures as inputs, and in record mode a live import
 * ([LiveImport]) as `phoneagent.liveSession` and `phoneagent.liveName`. The mode and the import
 * are parsed while the build is configured, so a bad value, or a writing mode on CI, fails before
 * anything runs. In the writing modes the test task runs only the replay tests and is never cached
 * or up to date: it writes `src/test/resources/sessions`, and a cache hit would skip the writes.
 *
 * With a live import, git compares the commit its `live.json` names with this checkout's
 * `src/main` and the files the app's owners come from ([LiveBuildSource]) when the test task
 * starts, not at configuration, and the result goes to the test JVM as `phoneagent.liveCommit`,
 * `phoneagent.liveCoreChanges` and `phoneagent.liveOwnersChanges`, nothing when there is none.
 * The test JVM judges it with the import's other checks; it runs no git itself.
 */
class SessionReplayConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            val mode =
                SessionSnapshotMode.parse(
                    providers.gradleProperty(SessionSnapshotMode.PROPERTY).orNull,
                    SessionSnapshotMode.isCi(providers.environmentVariable("CI").orNull),
                )
            val live =
                LiveImport.parse(
                    providers.gradleProperty(LiveImport.SESSION_PROPERTY).orNull,
                    providers.gradleProperty(LiveImport.NAME_PROPERTY).orNull,
                    mode,
                    isolated.rootProject.projectDirectory.asFile,
                )
            pluginManager.withPlugin("java") {
                val root = layout.projectDirectory.dir(FIXTURES).asFile
                val arguments =
                    objects.newInstance<SessionReplayArguments>().apply {
                        this.mode.set(mode.wire)
                        directory.set(root.absolutePath)
                        fixtures.from(root)
                        live?.let { import ->
                            liveSession.set(import.session.path)
                            liveName.set(import.name)
                            liveBuild.set(
                                providers.of(LiveBuildSource::class.java) {
                                    parameters.manifest.set(File(import.session, MANIFEST))
                                    parameters.project.set(layout.projectDirectory)
                                },
                            )
                        }
                    }
                tasks.named<Test>("test") {
                    jvmArgumentProviders.add(arguments)
                    if (mode.writes) {
                        filter.includeTestsMatching(REPLAY_TESTS)
                        doNotTrackState("-P${SessionSnapshotMode.PROPERTY}=${mode.wire} writes $FIXTURES")
                    }
                }
            }
        }

    private companion object {
        const val FIXTURES = "src/test/resources/sessions"
        const val REPLAY_TESTS = "dev.phoneagent.core.replay.*"
        const val MANIFEST = "live.json"
    }
}

/** The system properties of [SessionReplayConventionPlugin]; the fixtures count by relative path. */
abstract class SessionReplayArguments : CommandLineArgumentProvider {
    /** The mode's [SessionSnapshotMode.wire] name. */
    @get:Input
    abstract val mode: Property<String>

    /** The fixture files, as inputs of the test task. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fixtures: ConfigurableFileCollection

    /** Where the fixtures are; the path itself is not an input, so the cache key is relocatable. */
    @get:Internal
    abstract val directory: Property<String>

    /** The live import's directory ([LiveImport.session]), when there is one; record mode is never cached. */
    @get:Internal
    abstract val liveSession: Property<String>

    /** The live import's fixture name ([LiveImport.name]), when there is one. */
    @get:Input
    @get:Optional
    abstract val liveName: Property<String>

    /** What git says about the live import's build ([LiveBuildSource]), asked when the arguments are. */
    @get:Internal
    abstract val liveBuild: Property<String>

    override fun asArguments(): Iterable<String> {
        val build = liveBuild.orNull?.split(' ')
        return listOf("-Dphoneagent.sessionSnapshot=${mode.get()}", "-Dphoneagent.sessionFixtures=${directory.get()}") +
            listOfNotNull(
                liveSession.orNull?.let { "-Dphoneagent.liveSession=$it" },
                liveName.orNull?.let { "-Dphoneagent.liveName=$it" },
                build?.let { "-Dphoneagent.liveCommit=${it[0]}" },
                build?.let { "-Dphoneagent.liveCoreChanges=${it[1]}" },
                build?.let { "-Dphoneagent.liveOwnersChanges=${it[2]}" },
            )
    }
}
