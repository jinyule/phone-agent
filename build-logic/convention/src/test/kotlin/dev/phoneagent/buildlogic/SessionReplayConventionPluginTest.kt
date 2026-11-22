package dev.phoneagent.buildlogic

import org.gradle.api.InvalidUserDataException
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `phoneagent.session-replay` on a bare Java project: what the test task gets, and what fails at configuration. */
class SessionReplayConventionPluginTest {
    @TempDir
    lateinit var dir: File

    @BeforeEach
    fun createProject() {
        File(dir, "settings.gradle").writeText("rootProject.name = 'replay-check'\n")
        File(dir, "build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'phoneagent.session-replay'
            }
            tasks.register('showTestArguments') {
                def test = tasks.named('test')
                doLast {
                    def t = test.get()
                    println("ARGS " + t.allJvmArgs.findAll { it.startsWith('-Dphoneagent.') })
                    println("INCLUDES " + t.filter.includePatterns)
                }
            }
            """.trimIndent(),
        )
    }

    /** A run with `CI` set to [ci] (`null`: unset), whatever the environment running these tests says. */
    private fun runner(
        ci: String?,
        vararg args: String,
    ): GradleRunner {
        val environment = System.getenv() - "CI" + listOfNotNull(ci?.let { "CI" to it })
        return GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withEnvironment(environment)
            .withArguments(listOf("showTestArguments", "--stacktrace") + args)
    }

    /** The `-Dphoneagent.` arguments `showTestArguments` printed. */
    private fun arguments(output: String): List<String> =
        output
            .lines()
            .single { it.startsWith("ARGS [") }
            .removePrefix("ARGS [")
            .removeSuffix("]")
            .split(", ")

    @Test
    fun theTestTaskGetsReplayAndTheFixtureDirectoryByDefault() {
        val output = runner(ci = null).build().output
        val fixtures = File(dir.canonicalFile, "src/test/resources/sessions").path
        assertTrue("-Dphoneagent.sessionSnapshot=replay" in output, output)
        assertTrue("-Dphoneagent.sessionFixtures=$fixtures" in output, output)
        assertTrue("INCLUDES []" in output, output)
    }

    @Test
    fun refreshRunsOnlyTheReplayTests() {
        val output = runner(ci = null, "-PsessionSnapshot=refresh").build().output
        assertTrue("-Dphoneagent.sessionSnapshot=refresh" in output, output)
        assertTrue("INCLUDES [dev.phoneagent.core.replay.*]" in output, output)
    }

    @Test
    fun anUnknownModeFailsAtConfiguration() {
        val output = runner(ci = null, "-PsessionSnapshot=replayy").buildAndFail().output
        assertTrue("-PsessionSnapshot=replayy: expected one of replay, record, refresh" in output, output)
    }

    @Test
    fun recordOnCiFailsAtConfiguration() {
        val output = runner(ci = "true", "-PsessionSnapshot=record").buildAndFail().output
        assertTrue("on CI: CI only replays" in output, output)
    }

    @Test
    fun replayOnCiPasses() {
        val output = runner(ci = "true", "-PsessionSnapshot=replay").build().output
        assertTrue("-Dphoneagent.sessionSnapshot=replay" in output, output)
    }

    @Test
    fun noLiveImportPassesNoLiveProperties() {
        val output = runner(ci = null, "-PsessionSnapshot=record").build().output
        assertTrue("-Dphoneagent.sessionSnapshot=record" in output, output)
        assertTrue("-Dphoneagent.live" !in output, output)
    }

    @Test
    fun aLiveImportPassesItsDirectoryFromTheRootAndItsName() {
        val output =
            runner(ci = null, "-PsessionSnapshot=record", "-PliveSession=runs/r1/../r2", "-PliveName=web-cart-2")
                .build()
                .output
        val session = File(dir.canonicalFile, "runs/r2").path
        assertTrue("-Dphoneagent.liveSession=$session" in arguments(output), output)
        assertTrue("-Dphoneagent.liveName=web-cart-2" in arguments(output), output)
        assertTrue("INCLUDES [dev.phoneagent.core.replay.*]" in output, output)
    }

    @Test
    fun anAbsoluteLiveDirectoryIsKept() {
        val absolute = File(dir.absoluteFile, "elsewhere/pulled").path
        val output =
            runner(ci = null, "-PsessionSnapshot=record", "-PliveSession=$absolute", "-PliveName=x").build().output
        assertTrue("-Dphoneagent.liveSession=$absolute" in arguments(output), output)
    }

    @Test
    fun aLiveImportInReplayFailsAtConfiguration() {
        val output = runner(ci = null, "-PliveSession=runs/r1", "-PliveName=web-cart").buildAndFail().output
        assertTrue("record mode only" in output, output)
    }

    @Test
    fun aLiveImportInRefreshFailsAtConfiguration() {
        val output =
            runner(ci = null, "-PsessionSnapshot=refresh", "-PliveSession=runs/r1", "-PliveName=web-cart")
                .buildAndFail()
                .output
        assertTrue("record mode only" in output, output)
    }

    @Test
    fun aLiveDirectoryWithoutANameFails() {
        val output = runner(ci = null, "-PsessionSnapshot=record", "-PliveSession=runs/r1").buildAndFail().output
        assertTrue("-PliveSession and -PliveName go together" in output, output)
    }

    @Test
    fun aLiveNameWithoutADirectoryFails() {
        val output = runner(ci = null, "-PsessionSnapshot=record", "-PliveName=web-cart").buildAndFail().output
        assertTrue("-PliveSession and -PliveName go together" in output, output)
    }

    @Test
    fun aBlankLiveDirectoryFails() {
        val output =
            runner(
                ci = null,
                "-PsessionSnapshot=record",
                "-PliveSession= ",
                "-PliveName=web-cart",
            ).buildAndFail().output
        assertTrue("-PliveSession is blank" in output, output)
    }

    @Test
    fun aLiveDirectoryThatIsNoPathFailsWithoutQuotingIt() {
        val failure =
            assertThrows<InvalidUserDataException> {
                LiveImport.parse(MARKED + Char(0) + "/later", "web-cart", SessionSnapshotMode.RECORD, dir)
            }
        assertEquals("-PliveSession is not a path", failure.message)
        assertNull(failure.cause)
    }

    @Test
    fun aLiveNameThatIsNoFixtureNameFails() {
        // The name is not quoted: it may be anything, a key too.
        val names = listOf("Web-cart", "web_cart", "web--cart", "-web", "../web", "synthetic-MARKER-qz")
        val refused =
            names.associateWith { name ->
                val output =
                    runner(ci = null, "-PsessionSnapshot=record", "-PliveSession=runs/r1", "-PliveName=$name")
                        .buildAndFail()
                        .output
                "-PliveName: a fixture's name is lower-case" in output && "MARKER" !in output
            }
        assertEquals(names.associateWith { true }, refused)
    }

    private companion object {
        /** A value of -PliveSession, which a failure does not quote. */
        const val MARKED = "synthetic-session-dir-mq"
    }
}
