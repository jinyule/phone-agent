package dev.phoneagent.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** How [ciCommands] reads the runs of a workflow: which ones it refuses, and which words name a task. */
class CiCommandsTest {
    /**
     * The tasks of [tasks] that no command of [workflow] that gates a merge runs, or the message
     * reading the workflow fails with: a failure is a value the assertions compare.
     */
    private fun missing(
        workflow: String,
        tasks: Set<String> = TASKS,
    ): Any =
        runCatching {
            notRunByCi(tasks, ciCommands(workflow).filter { it.gates })
        }.getOrElse { "failed: ${it.message}" }

    /**
     * A workflow whose job `a`, which [GATE_JOB] needs, runs every task of [TASKS] but
     * `:a:verifyDirect`, then [steps] (indented as its steps).
     */
    private fun gated(steps: String = ""): String =
        "jobs:\n  a:\n    steps:\n      - run: ./gradlew verifyCiRunsChecks :a:koverVerify\n" + steps +
            "  $GATE_JOB:\n    needs: [a]\n    steps:\n      - run: echo done\n"

    private val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()

    @Test
    fun aFoldedRunFailsNamingItsLine() {
        // YAML folds these lines into one, so the shell would get a comment, an echo or an if that
        // runs on over what reads here as the next lines.
        val folded =
            listOf(
                "      - run: >\n          ./gradlew\n          :a:verifyDirect\n",
                "      - run: >\n          ./gradlew\n          :a:other  # build\n          :a:verifyDirect  # gate\n",
                "      - run: >\n          echo\n          ./gradlew :a:verifyDirect\n",
                "      - run: >\n          # check\n          ./gradlew :a:verifyDirect\n",
                "      - name: x\n        run: >-\n          # disabled\n          ./gradlew :a:verifyDirect\n",
                "      - run: >\n          if\n          ./gradlew :a:verifyDirect;\n          then echo ok; fi\n",
            ).map(::gated)
        val app = ":app:assembleDebug :app:testDebugUnitTest :app:testReleaseUnitTest"
        val realFolded =
            real.replace(
                "run: ./gradlew $app :app:verifyDebugClassBoundaries",
                "run: >\n          ./gradlew --continue\n          $app  # build and test\n" +
                    "          :app:verifyDebugClassBoundaries",
            )
        assertTrue(realFolded != real)
        assertEquals(
            (folded + realFolded).map {
                val line = it.lines().indexOfFirst { line -> "run: >" in line }
                val header = it.lines()[line].substringAfter("run: ")
                "failed: $CI_WORKFLOW:${line + 1}: a folded block scalar '$header'; only literal ones ('|') are read"
            },
            folded.map { missing(it) } + missing(realFolded, REAL_TASKS),
        )
    }

    @Test
    fun aDoubleQuotedRunWithABackslashFailsNamingItsLine() {
        // YAML reads `\"` as a quote and `\t` as a tab, which leaves the task out.
        val escaped =
            listOf(
                "\"./gradlew :a:verifyDirect -x $BS\":a:verifyDirect$BS\"\"",
                "\"./gradlew :a:verifyDirect -x${BS}t:a:verifyDirect\"",
            )
        assertEquals(
            escaped.map { "failed: $CI_WORKFLOW:5: a backslash in a double-quoted scalar '$it'" },
            escaped.map { missing(gated("      - run: $it\n")) },
        )
        val singleQuoted = "      - run: './gradlew :a:verifyDirect -x '':a:verifyDirect'''\n"
        assertEquals(listOf(":a:verifyDirect"), missing(gated(singleQuoted)))
    }

    @Test
    fun aSingleQuotedRunReadsTwoQuotesAsOne() {
        // YAML gives the shell `-Pnote='x :a:verifyDirect'`, one word.
        val inAProperty =
            listOf(
                "'./gradlew help -Pnote=''x :a:verifyDirect'''",
                "'./gradlew help -Dnote=''x :a:verifyDirect'''",
            )
        assertEquals(
            inAProperty.map { listOf(":a:verifyDirect") },
            inAProperty.map { missing(gated("      - run: $it\n")) },
        )
        val namedAfter = "      - run: './gradlew -Pnote=''x y'' :a:verifyDirect'\n"
        assertEquals(emptyList<String>(), missing(gated(namedAfter)))
    }

    @Test
    fun aByteOrderMarkAtTheStartIsLeftOutAndOtherSpacesDoNotIndent() {
        val ifFalse = gated("      - name: x\n        if: false\n        run: ./gradlew :a:verifyDirect\n")
        assertEquals(listOf(":a:verifyDirect"), missing("$BOM$ifFalse"))
        assertEquals(emptyList<String>(), missing("$BOM$real", REAL_TASKS))
        val noBreakSpace = ifFalse.replace("        if:", "        ${Char(0xA0)}if:")
        assertTrue(noBreakSpace != ifFalse)
        assertEquals("failed: $CI_WORKFLOW:6: indented with another character than a space", missing(noBreakSpace))
    }

    @Test
    fun aTaskNamedOnlyInAPropertyOrWithTheTaskGraphIsNotRun() {
        val runs =
            listOf(
                "./gradlew --task-graph :a:verifyDirect",
                "./gradlew help --project-prop=note=:a:verifyDirect",
                "./gradlew help --system-prop=note=:a:verifyDirect",
                "./gradlew help --project-prop note=:a:verifyDirect",
                "./gradlew help -P note=:a:verifyDirect",
                "./gradlew help -Pnote=\":a:verifyDirect\"",
                "./gradlew help -Dnote=':a:verifyDirect'",
                "./gradlew help -Pnote=\"x :a:verifyDirect\"",
                "./gradlew help \"-Pnote=:a:verifyDirect\"",
                "|\n          args=(help -Pnote=:a:verifyDirect)\n          ./gradlew \"\${args[@]}\"",
            )
        assertEquals(runs.map { listOf(":a:verifyDirect") }, runs.map { missing(gated("      - run: $it\n")) })
        val withProperties =
            listOf(
                "./gradlew -Pa=b :a:verifyDirect -Dc=\"d e\" --project-prop=f=g",
                "CI=true ./gradlew -P a=b :a:verifyDirect",
                "./gradlew --system-prop x=1 :a:verifyDirect -P'y=2'",
            )
        assertEquals(
            withProperties.map { emptyList<String>() },
            withProperties.map { missing(gated("      - run: $it\n")) },
        )
    }

    @Test
    fun aQuotedPropertyOptionEndsAtItsOwnClosingQuote() {
        // The shell ends a quoted option at its closing quote, which opens nothing; nor does a
        // quote around another command's text, even when an option stands inside it.
        val leftOut =
            listOf(
                "./gradlew :a:verifyDirect \"-Pa=b\" -x \":a:verifyDirect\"",
                "|\n          ./gradlew :a:verifyDirect '-Pa=b' -x ':a:verifyDirect'",
                "./gradlew :a:verifyDirect \"--project-prop=a=b\" -x \":a:verifyDirect\"",
                "|\n          ./gradlew :a:verifyDirect \"-Pa=b\" -x :a:verifyDirect --continue\n          echo \"a done\"",
                "|\n          args=(:a:verifyDirect --continue)\n          echo \"running with -Pci=true\"\n" +
                    "          ./gradlew -x :a:verifyDirect \"\${args[@]}\"",
                "|\n          ./gradlew :a:verifyDirect \"-Dorg.gradle.jvmargs=-Xmx4g -XX:+UseParallelGC\" " +
                    "-x :a:verifyDirect\n          echo \"done\"",
                "./gradlew help \"-Pnote=x :a:verifyDirect\"",
                "./gradlew help '-Pnote=x :a:verifyDirect'",
                "./gradlew help \"--system-prop=note=x :a:verifyDirect\"",
                "./gradlew help \"-P\" note=:a:verifyDirect",
                "./gradlew help '--project-prop' \"note=:a:verifyDirect\"",
            )
        assertEquals(leftOut.map { listOf(":a:verifyDirect") }, leftOut.map { missing(gated("      - run: $it\n")) })
        // What follows the closing quote in the same word is still the option's value.
        val goesOn =
            listOf("./gradlew help \"-Pa=b\"c=:a:verifyDirect", "./gradlew help \"-Pa=b\"\"c :a:verifyDirect\"")
        assertEquals(goesOn.map { listOf(":a:verifyDirect") }, goesOn.map { missing(gated("      - run: $it\n")) })
        val named =
            listOf(
                "|\n          ./gradlew \"-Dorg.gradle.jvmargs=-Xmx4g -XX:+UseParallelGC\" :a:verifyDirect\n" +
                    "          echo \"done\"",
                "./gradlew \"-Pa=b\" :a:verifyDirect '-Dc=d' \"-P\" e=f",
            )
        assertEquals(named.map { emptyList<String>() }, named.map { missing(gated("      - run: $it\n")) })
        val app = ":app:verifyReleaseSettingsWriters --continue"
        val echoAfter =
            real
                .replace(
                    "run: ./gradlew :app:assembleDebug",
                    "run: |\n          ./gradlew :app:assembleDebug",
                ).replace(
                    " $app\n",
                    " $app \"-PbuildNumber=\$GITHUB_RUN_NUMBER\" -x :app:verifyReleaseSettingsWriters\n" +
                        "          echo \"app done\"\n",
                )
        assertTrue(echoAfter.contains("echo \"app done\"") && echoAfter.contains("run: |\n          ./gradlew :app:"))
        assertEquals(listOf(":app:verifyReleaseSettingsWriters"), missing(echoAfter, REAL_TASKS))
    }

    @Test
    fun aPropertyOptionInsideAWordIsNoOption() {
        // `a-P` is one word to the shell, so the `-x` after it is Gradle's and leaves the task out.
        val run = "      - run: ./gradlew :a:verifyDirect a-P -x :a:verifyDirect\n"
        assertEquals(listOf(":a:verifyDirect"), missing(gated(run)))
    }

    @Test
    fun anEscapedQuoteOpensNoQuote() {
        val leftOut =
            listOf(
                "./gradlew :a:verifyDirect -Pmsg=a$BS\"b -x :a:verifyDirect -Pz=c$BS\"d",
                "|\n          ./gradlew :a:verifyDirect -Pmsg=a$BS\"b -x :a:verifyDirect\n          echo \"done\"",
                "|\n          ./gradlew :a:verifyDirect -Pmsg=\"a$BS\"b\" -x :a:verifyDirect\n          echo \"done\"",
                "./gradlew help \"-Pnote=a$BS\"b :a:verifyDirect\"",
                "|\n          echo it$BS's\n          ./gradlew help '-Pnote=:a:verifyDirect'",
            )
        assertEquals(leftOut.map { listOf(":a:verifyDirect") }, leftOut.map { missing(gated("      - run: $it\n")) })
    }

    @Test
    fun aLineEndingWithABackslashGoesOnInTheSameWord() {
        // The shell leaves out the backslash and the line break, YAML the block's indentation.
        val leftOut =
            listOf(
                "./gradlew :a:verifyDirect -$BS\n          x :a:verifyDirect",
                "./gradlew :a:verifyDirect -x :a:$BS\n          verifyDirect",
                "./gradlew :a:verifyDirect -x$BS\n          :a:verifyDirect",
                "./gradlew :a:verifyDirect -x $BS\n          :a:verifyDirect",
                "./gradlew --dry-$BS\n          run :a:verifyDirect",
                "./gradlew --task-$BS\n          graph :a:verifyDirect",
            )
        assertEquals(
            leftOut.map { listOf(":a:verifyDirect") },
            leftOut.map { missing(gated("      - run: |\n          $it\n")) },
        )
        // Two spaces deeper than the block: `-` and `x` stay two words.
        val deeper = "      - run: |\n          ./gradlew :a:verifyDirect -$BS\n            x :a:verifyDirect\n"
        assertEquals(emptyList<String>(), missing(gated(deeper)))
    }

    @Test
    fun gradlewAssignedToAVariableIsNoCall() {
        val assigned = "|\n          GRADLE=./gradlew\n          echo \"would run \$GRADLE :a:verifyDirect\""
        assertEquals(listOf(":a:verifyDirect"), missing(gated("      - run: $assigned\n")))
        val assignedAndCalled = "|\n          GRADLE=./gradlew\n          CI=true ./gradlew :a:verifyDirect"
        assertEquals(emptyList<String>(), missing(gated("      - run: $assignedAndCalled\n")))
    }

    @Test
    fun anotherCommandsXCountsAndTheFailureSaysSo() {
        val others = listOf("tar -xvf tools.tgz", "set -xv")
        assertEquals(
            listOf("vf", "v").map {
                "failed: $CI_WORKFLOW: a command of job a leaves out '$it', " +
                    "which Gradle may take for :a:verifyDirect; " +
                    "write the path or the name of a task it leaves out in full " +
                    "(any -x of the run counts, also one given to another command than gradlew):"
            },
            others.map {
                "${missing(
                    gated("      - run: |\n          $it\n          ./gradlew :a:verifyDirect\n"),
                )}".lines().first()
            },
        )
    }

    @Test
    fun theRealWorkflowReadsAndRunsTheChecks() {
        assertEquals(emptyList<String>(), missing(real, REAL_TASKS))
    }
}

/** What the `check` of the build [CiCommandsTest]'s workflows are checked against runs. */
private val TASKS = setOf(":verifyCiRunsChecks", ":a:verifyDirect", ":a:koverVerify")

/** A backslash. */
private const val BS = "\\"

/** U+FEFF, a byte order mark. */
private val BOM = Char(0xFEFF)
