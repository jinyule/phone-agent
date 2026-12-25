package dev.phoneagent.buildlogic

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.TaskOutcome.FROM_CACHE
import org.gradle.testkit.runner.TaskOutcome.SUCCESS
import org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * [analyzeAfreshWhenAsked], the step [detektAnalyzesAfreshWhenAsked] takes with detekt's task type,
 * in real builds with a cacheable stand-in for detekt's task (`analysis`) beside another cacheable
 * task (`other`), a private build cache and the configuration cache on, the property set and unset
 * from run to run. Only TestKit's public view is read: the tasks' outcomes and whether the
 * configuration cache entry was reused.
 */
@Timeout(value = 6, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FreshDetektBuildTest {
    @TempDir
    lateinit var dir: File

    private fun project() {
        File(dir, "settings.gradle").writeText(
            "rootProject.name = 'fresh'\nbuildCache { local { directory = new File(rootDir, 'cache') } }\n",
        )
        // A plugin of build-logic puts its classes on the build script's classpath.
        File(dir, "build.gradle").writeText(
            """
            plugins { id 'phoneagent.module-boundaries' }
            import dev.phoneagent.buildlogic.FreshDetektKt
            @CacheableTask
            abstract class Analysis extends DefaultTask {
                @OutputFile abstract RegularFileProperty getReport()
                @TaskAction void analyze() { report.get().asFile.text = 'analyzed' }
            }
            @CacheableTask
            abstract class Other extends DefaultTask {
                @OutputFile abstract RegularFileProperty getResult()
                @TaskAction void work() { result.get().asFile.text = 'done' }
            }
            tasks.register('analysis', Analysis) { report = layout.buildDirectory.file('analysis.txt') }
            FreshDetektKt.analyzeAfreshWhenAsked(project, Analysis)
            tasks.register('other', Other) { result = layout.buildDirectory.file('other.txt') }
            """.trimIndent() + "\n",
        )
    }

    /**
     * A build that looks at the files themselves. With file system watching, the daemon may trust
     * what it knew of `build/` after the last build until the event of [wipeOutputs] reaches it.
     */
    private fun runner(vararg args: String): GradleRunner {
        val options = listOf("--build-cache", "--configuration-cache", "--no-watch-fs", "--stacktrace")
        return GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withArguments(listOf("analysis", "other") + options + args)
    }

    /** The outcomes of `analysis` and `other`, and whether the configuration cache entry was reused. */
    private fun run(vararg args: String): Triple<TaskOutcome?, TaskOutcome?, Boolean> {
        val result = runner(*args).build()
        return Triple(
            result.task(":analysis")?.outcome,
            result.task(":other")?.outcome,
            "Reusing configuration cache." in result.output,
        )
    }

    private fun wipeOutputs() {
        File(dir, "build").deleteRecursively()
    }

    @Test
    fun withThePropertyTheAnalysisAlwaysRunsAndIsNotStoredWithoutItItIsUpToDateAndCached() {
        project()
        val on = "-P$FRESH_DETEKT_PROPERTY=true"
        val seen = mutableListOf<Pair<String, Triple<TaskOutcome?, TaskOutcome?, Boolean>>>()
        seen += "on, first" to run(on)
        seen += "on, again" to run(on)
        seen += "off, after on" to run()
        seen += "on, after off" to run(on)
        wipeOutputs()
        seen += "off, outputs wiped: on stored nothing" to run()
        wipeOutputs()
        seen += "off, outputs wiped again" to run()
        wipeOutputs()
        seen += "on, outputs wiped, cache holds the entry" to run(on)
        seen += "explicit false" to run("-P$FRESH_DETEKT_PROPERTY=false")

        assertEquals(
            listOf(
                "on, first" to Triple(SUCCESS, SUCCESS, false),
                "on, again" to Triple(SUCCESS, UP_TO_DATE, true),
                "off, after on" to Triple(UP_TO_DATE, UP_TO_DATE, false),
                "on, after off" to Triple(SUCCESS, UP_TO_DATE, false),
                "off, outputs wiped: on stored nothing" to Triple(SUCCESS, FROM_CACHE, false),
                "off, outputs wiped again" to Triple(FROM_CACHE, FROM_CACHE, true),
                "on, outputs wiped, cache holds the entry" to Triple(SUCCESS, FROM_CACHE, false),
                "explicit false" to Triple(UP_TO_DATE, UP_TO_DATE, false),
            ).joinToString("\n"),
            seen.joinToString("\n"),
        )
    }

    @Test
    fun anotherValueOfThePropertyFailsTheBuildNamingIt() {
        project()

        val output = runner("-P$FRESH_DETEKT_PROPERTY=yes").buildAndFail().output

        assertTrue("$FRESH_DETEKT_PROPERTY is 'yes'; it is true, false or unset" in output, output)
    }
}
