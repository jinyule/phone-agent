package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * `verifyCiRunsChecks`: which commands of a workflow gate a merge, when a task counts as run by
 * them, and what is read as the verify tasks `check` runs.
 */
class VerifyCiRunsChecksTaskTest {
    @TempDir
    lateinit var dir: File

    private val task by lazy { build("") }

    /**
     * The message the task fails with for [workflow], checking [tasks] as what `check` runs; null
     * when it passes.
     */
    private fun failure(
        workflow: String,
        tasks: Set<String> = TASKS,
    ): String? {
        val task = task
        File(dir, CI_WORKFLOW).writeText(workflow)
        task.checkRuns.set(tasks)
        task.marker.set(File(dir, "out/verified"))
        val thrown = runCatching { task.verify() }.exceptionOrNull() ?: return null
        return assertInstanceOf(GradleException::class.java, thrown).message
    }

    /**
     * The tasks the task reports as not run for [workflow], one line each; empty when it passes,
     * and the whole message when it fails naming no task.
     */
    private fun missing(
        workflow: String,
        tasks: Set<String> = TASKS,
    ): List<String> {
        val message = failure(workflow, tasks) ?: return emptyList()
        return message
            .lines()
            .filter { it.startsWith("  :") }
            .map { it.trim() }
            .ifEmpty { listOf(message) }
    }

    /**
     * A workflow whose job `a`, which [GATE_JOB] needs, runs every task of [TASKS] but
     * `:a:verifyDirect`, then [steps] (indented as its steps); [jobs] are more jobs before the gate.
     */
    private fun gated(
        steps: String = "",
        jobs: String = "",
    ): String =
        "jobs:\n  a:\n    steps:\n      - run: ./gradlew verifyCiRunsChecks :a:koverVerify\n" + steps + jobs +
            "  $GATE_JOB:\n    needs: [a]\n    steps:\n      - run: echo done\n"

    @Test
    fun aStepsRunOfOneLineOrABlockRunsTheTasksItNames() {
        assertEquals(listOf(":a:verifyDirect"), missing(gated()))
        val runs =
            listOf(
                "      - run: ./gradlew :a:verifyDirect --continue\n",
                "      - name: by name\n        run: ./gradlew verifyDirect\n",
                "      - run: |\n          args=(:a:verifyDirect --continue)\n\n          ./gradlew \"\${args[@]}\"\n",
                "      - name: quoted\n        run: \"./gradlew :a:verifyDirect\"\n",
            )
        assertEquals(runs.map { emptyList<String>() }, runs.map { missing(gated(it)) })
    }

    @Test
    fun namesOutsideAStepsRunDoNotCount() {
        val steps =
            listOf(
                "      # :a:verifyDirect\n      - run: ./gradlew check\n",
                "      - name: Runs :a:verifyDirect\n        run: ./gradlew check\n",
                "      - run: ./gradlew check # :a:verifyDirect\n",
                "      - run: |\n          # :a:verifyDirect\n          ./gradlew check\n",
                "      - name: x\n        env:\n          TASKS: :a:verifyDirect\n        run: ./gradlew check\n",
                "      - name: x\n        env:\n          run: ./gradlew :a:verifyDirect\n        run: echo hi\n",
                "      - uses: some/action@v1\n        with:\n          run: ./gradlew :a:verifyDirect\n",
                "      - uses: actions/github-script@v7\n        with:\n          script: |\n" +
                    "            run: ./gradlew :a:verifyDirect\n",
                "      - run: ./gradlew check -x :a:verifyDirect --exclude-task=:a:verifyDirect\n",
            )
        assertEquals(steps.map { listOf(":a:verifyDirect") }, steps.map { missing(gated(it)) })
    }

    @Test
    fun aCommandThatLeavesATaskOutDoesNotRunIt() {
        val steps =
            listOf(
                "      - run: ./gradlew verifyDirect -x :a:verifyDirect\n",
                "      - run: ./gradlew :a:verifyDirect -x :a:verifyDirect\n",
                "      - run: ./gradlew :a:verifyDirect --exclude-task verifyDirect\n",
                "      - run: |\n          args=(:a:verifyDirect)\n          ./gradlew \"\${args[@]}\" -x verifyDirect\n",
            )
        assertEquals(steps.map { listOf(":a:verifyDirect") }, steps.map { missing(gated(it)) })
        val leftOutAnother = "      - run: ./gradlew :a:verifyDirect -x :a:other -x other\n"
        assertEquals(emptyList<String>(), missing(gated(leftOutAnother)))
        val leftOutByAnother =
            "      - run: ./gradlew check -x :a:verifyDirect\n" +
                "      - run: ./gradlew :a:verifyDirect\n"
        assertEquals(emptyList<String>(), missing(gated(leftOutByAnother)))
        val namedAfterALeftOutOne = "      - run: ./gradlew -x :a:other :a:verifyDirect\n"
        assertEquals(emptyList<String>(), missing(gated(namedAfterALeftOutOne)))
    }

    @Test
    fun aTaskLeftOutAttachedRelativelyOrOnTheNextLineIsLeftOut() {
        val steps =
            listOf(
                "      - run: ./gradlew :a:verifyDirect -x a:verifyDirect\n",
                "      - run: ./gradlew verifyDirect --exclude-task=a:verifyDirect\n",
                "      - run: ./gradlew :a:verifyDirect -x:a:verifyDirect\n",
                "      - run: ./gradlew :a:verifyDirect -xverifyDirect\n",
                "      - run: |\n          ./gradlew :a:verifyDirect -x $BS\n            :a:verifyDirect\n",
                "      - run: |\n          ./gradlew :a:verifyDirect --exclude-task $BS\n            verifyDirect --continue\n",
            )
        assertEquals(steps.map { listOf(":a:verifyDirect") }, steps.map { missing(gated(it)) })
        val notTheTask =
            listOf(
                "      - run: ./gradlew :a:verifyDirect -x :b:verifyDirect -x b:verifyDirect -x lint -xother\n",
                "      - run: ./gradlew :a:verifyDirect -x direct -x :a:direct\n",
                "      - run: |\n          # -x $BS\n          ./gradlew :a:verifyDirect\n",
                "      - run: |\n          ./gradlew :a:verifyDirect $BS\n            --continue\n",
            )
        assertEquals(notTheTask.map { emptyList<String>() }, notTheTask.map { missing(gated(it)) })
    }

    @Test
    fun aTaskLeftOutByWhatGradleMayTakeForItFailsTheCheckQuotingTheCommand() {
        val leftOut =
            listOf(":a:vD", "vD", "verifyDir", ":a:verifydirect", "verify-direct", ":a:verifyDirect-", "A:verifyDirect")
        assertEquals(
            leftOut.map {
                val left = if (':' in it && !it.startsWith(':')) ":$it" else it
                "$CI_WORKFLOW: a command of job a leaves out '$left', which Gradle may take for :a:verifyDirect; " +
                    "write the path or the name of a task it leaves out in full " +
                    "(any -x of the run counts, also one given to another command than gradlew):\n" +
                    "./gradlew :a:verifyDirect -x $it"
            },
            leftOut.map { failure(gated("      - run: ./gradlew :a:verifyDirect -x $it\n")) },
        )
    }

    @Test
    fun theRealWorkflowLeavingATaskOutRelativelyOrOnTheNextLineMissesIt() {
        val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()
        val target = ":app:verifyReleaseSettingsWriters"
        val relative = real.replace(" $target ", " $target -x app:verifyReleaseSettingsWriters ")
        val attached = real.replace(" $target ", " $target -x$target ")
        val continued =
            real
                .replace("        run: ./gradlew spotlessCheck", "        run: |\n          ./gradlew spotlessCheck")
                .replace("verifyDetektCanary ", "verifyDetektCanary -x $BS\n          :privileged:verifyDetektCanary ")
        assertEquals(
            listOf(listOf(target), listOf(target), listOf(":privileged:verifyDetektCanary")),
            listOf(relative, attached, continued).map {
                assertTrue(it != real)
                missing(it, REAL_TASKS)
            },
        )
    }

    @Test
    fun aShellCommentStartsAfterAnOperatorAsAfterABlank() {
        val operators = listOf(" ", ";", "&", "|", "(", ")")
        assertEquals(
            operators.associateWith { listOf(":a:verifyDirect") },
            operators.associateWith {
                missing(gated("      - run: |\n          ./gradlew --continue$it# :a:verifyDirect\n"))
            },
        )
        assertEquals(emptyList<String>(), missing(gated("      - run: ./gradlew a#b :a:verifyDirect\n")))
    }

    @Test
    fun aStepThatMayNotRunOrMayFailUnnoticedRunsNothing() {
        val steps =
            listOf(
                "      - if: false\n        run: ./gradlew :a:verifyDirect\n",
                "      - name: x\n        if: github.event_name == 'push'\n        run: ./gradlew :a:verifyDirect\n",
                "      - run: |\n          ./gradlew :a:verifyDirect\n        if: false\n",
                "      - continue-on-error: true\n        run: ./gradlew :a:verifyDirect\n",
            )
        assertEquals(steps.map { listOf(":a:verifyDirect") }, steps.map { missing(gated(it)) })
        val jobMayFail =
            "jobs:\n  a:\n    continue-on-error: true\n    steps:\n" +
                "      - run: ./gradlew verifyCiRunsChecks verifyDirect :a:koverVerify\n" +
                "  $GATE_JOB:\n    needs: [a]\n"
        assertEquals(TASKS.sorted(), missing(jobMayFail))
    }

    @Test
    fun aKeyTheReaderDoesNotReadFailsTheCheckNamingItsLine() {
        val keys =
            listOf(
                "if : false",
                "\"if\": false",
                "'if' : false",
                "continue-on-error : true",
                "!!str if: false",
                "&k if: false",
            )
        val workflows =
            keys.flatMap { key ->
                listOf(
                    key to gated("      - $key\n        run: ./gradlew :a:verifyDirect\n"),
                    key to gated("      - name: x\n        $key\n        run: ./gradlew :a:verifyDirect\n"),
                    key to gated("      - name: x\n        run: ./gradlew :a:verifyDirect\n        $key\n"),
                )
            } + ("continue-on-error : true" to gated().replace("  a:\n", "  a:\n    continue-on-error : true\n"))
        assertEquals(
            workflows.map { (key, workflow) ->
                val first =
                    workflow
                        .lines()
                        .first { key in it }
                        .trimStart()
                        .startsWith("- ")
                val why = if (first && key[0] in "&!") "an anchor, alias or tag" else "a key this does not read"
                "$CI_WORKFLOW:${lineOf(workflow, key)}: $why '$key'"
            },
            workflows.map { (_, workflow) -> failure(workflow) },
        )
    }

    @Test
    fun theRealWorkflowWithAKeyTheReaderDoesNotReadFailsTheCheck() {
        val target = ":app:verifyReleaseSettingsWriters"
        val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()
        val moved =
            real.replace(" $target --continue", " --continue").let {
                it.replace(
                    "\n  privileged-build:\n",
                    "      - if: false\n        run: ./gradlew $target\n\n  privileged-build:\n",
                )
            }
        assertTrue(moved.length > real.length)
        assertEquals(listOf(target), missing(moved, REAL_TASKS))
        val ifBlank = moved.replace("- if: false", "- if : false")
        val jobBlank = real.replace("  app:\n    runs-on:", "  app:\n    continue-on-error : true\n    runs-on:")
        assertTrue(jobBlank != real)
        assertEquals(
            listOf(
                "$CI_WORKFLOW:${lineOf(ifBlank, "if : false")}: a key this does not read 'if : false'",
                "$CI_WORKFLOW:${lineOf(
                    jobBlank,
                    "continue-on-error",
                )}: a key this does not read 'continue-on-error : true'",
            ),
            listOf(failure(ifBlank, REAL_TASKS), failure(jobBlank, REAL_TASKS)),
        )
    }

    /** The number (from 1) of the first line of [text] that holds [fragment]. */
    private fun lineOf(
        text: String,
        fragment: String,
    ): Int = text.lines().indexOfFirst { fragment in it } + 1

    @Test
    fun aRunThatCallsNoGradlewOrOnlyListsTasksRunsNothing() {
        val steps =
            listOf(
                "      - run: echo skipping :a:verifyDirect\n",
                "      - run: |\n          echo :a:verifyDirect\n          gradle :a:verifyDirect\n",
                "      - run: ./gradlew --dry-run :a:verifyDirect\n",
                "      - run: |\n          ./gradlew :a:verifyDirect -m\n",
            )
        assertEquals(steps.map { listOf(":a:verifyDirect") }, steps.map { missing(gated(it)) })
        val gradlew = listOf("gradlew", "../gradlew", "bash ./gradlew").map { "      - run: $it :a:verifyDirect\n" }
        assertEquals(gradlew.map { emptyList<String>() }, gradlew.map { missing(gated(it)) })
    }

    @Test
    fun gradlewIsCalledOnlyAsTheFirstWordOfACommand() {
        val mentions =
            listOf(
                "echo \"skipping ./gradlew :a:verifyDirect\"",
                "echo ./gradlew :a:verifyDirect",
                "echo skip && echo ./gradlew :a:verifyDirect",
                "if ./gradlew :a:verifyDirect; then echo ok; fi",
                "x\"./gradlew\" :a:verifyDirect",
            )
        assertEquals(mentions.map { listOf(":a:verifyDirect") }, mentions.map { missing(gated("      - run: $it\n")) })
        val calls =
            listOf(
                "cd . && ./gradlew :a:verifyDirect",
                "true; ./gradlew :a:verifyDirect",
                "false || ./gradlew :a:verifyDirect",
                "echo | ./gradlew :a:verifyDirect",
                "if true; then ./gradlew :a:verifyDirect; fi",
                "for t in :a:verifyDirect; do ./gradlew \$t; done",
                "CI=true GRADLE_OPTS=-Xmx1g ./gradlew :a:verifyDirect",
                "sh ./gradlew :a:verifyDirect",
                "|\n          echo hi\n            ./gradlew :a:verifyDirect",
            )
        assertEquals(calls.map { emptyList<String>() }, calls.map { missing(gated("      - run: $it\n")) })
    }

    @Test
    fun anOptionWithWhichGradleRunsNoTaskOrAPropertyNamingOneRunsNothing() {
        val options = listOf("--help", "-h", "-?", "--version", "-v", "--stop", "--status")
        assertEquals(
            options.map { listOf(":a:verifyDirect") },
            options.map { missing(gated("      - run: ./gradlew $it :a:verifyDirect\n")) },
        )
        val properties = listOf("-Pnote=:a:verifyDirect", "-Dnote=:a:verifyDirect", "-Dnote==verifyDirect")
        assertEquals(
            properties.map { listOf(":a:verifyDirect") },
            properties.map { missing(gated("      - run: ./gradlew help $it\n")) },
        )
    }

    @Test
    fun aJobThatMayNotRunOrAStepInAnotherShellRunsNothing() {
        val shell = "      - name: x\n        shell: cat {0}\n        run: ./gradlew :a:verifyDirect\n"
        assertEquals(listOf(":a:verifyDirect"), missing(gated(shell)))
        val inA = gated("      - run: ./gradlew :a:verifyDirect\n")
        val jobs =
            listOf(
                inA.replace("  a:\n", "  a:\n    if: false\n"),
                inA.replace("  a:\n", "  a:\n    if: github.event_name == 'push'\n"),
                inA.replace("  a:\n", "  a:\n    defaults:\n      run:\n        shell: cat {0}\n"),
                "defaults:\n  run:\n    shell: cat {0}\n$inA",
            )
        assertEquals(jobs.map { TASKS.sorted() }, jobs.map { missing(it) })
        val otherDefaults = inA.replace("  a:\n", "  a:\n    defaults:\n      run:\n        working-directory: .\n")
        assertEquals(emptyList<String>(), missing("defaults:\n  run:\n    working-directory: .\n$otherDefaults"))
    }

    @Test
    fun theRealWorkflowWithAnAppJobThatMayNotRunOrAnEchoMissesItsTasks() {
        val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()
        val target = ":app:verifyReleaseSettingsWriters"
        val ifFalse = real.replace("  app:\n    runs-on:", "  app:\n    if: false\n    runs-on:")
        val echo =
            real.replace(" $target --continue", " --continue").let {
                it.replace(
                    "\n  privileged-build:\n",
                    "      - run: echo \"skipping ./gradlew $target\"\n\n  privileged-build:\n",
                )
            }
        assertEquals(
            listOf(
                listOf(
                    ":app:verifyDebugClassBoundaries",
                    ":app:verifyDebugSettingsWriters",
                    ":app:verifyReleaseClassBoundaries",
                    target,
                ),
                listOf(target),
            ),
            listOf(ifFalse, echo).map {
                assertTrue(it != real)
                missing(it, REAL_TASKS)
            },
        )
    }

    @Test
    fun aTaskNamedOnlyInAJobTheGateDoesNotNeedIsNotRunForTheGate() {
        val orphan = "  extra:\n    steps:\n      - run: ./gradlew :a:verifyDirect\n"
        assertEquals(
            "$CI_WORKFLOW: no run command of a job $GATE_JOB needs names these tasks, which check runs:\n" +
                "  :a:verifyDirect (named only in job extra, which $GATE_JOB does not need)\n" +
                "List each in a job that $GATE_JOB needs (engineering-baseline §5).",
            failure(gated(jobs = orphan)),
        )
    }

    /** A workflow whose job `b` runs `:a:verifyDirect`, with [needs] as the gate's `needs:`. */
    private fun withJobB(needs: String): String =
        "jobs:\n  a:\n    steps:\n      - run: ./gradlew verifyCiRunsChecks :a:koverVerify\n" +
            "  b:\n    steps:\n      - run: ./gradlew :a:verifyDirect\n" +
            "  $GATE_JOB:\n    needs:$needs\n    steps:\n      - run: echo done\n"

    @Test
    fun theGateNeedsTheJobsItListsOnOneLineOrOnSeveral() {
        assertEquals(
            listOf(":a:verifyDirect (named only in job b, which $GATE_JOB does not need)"),
            missing(withJobB(" [a]")),
        )
        assertEquals(emptyList<String>(), missing(withJobB(" [a, b]")))
        assertEquals(emptyList<String>(), missing(withJobB(" [ \"a\", 'b' ] # both")))
        assertEquals(emptyList<String>(), missing(withJobB("\n      - a\n      - b")))
        assertEquals(emptyList<String>(), missing(withJobB("\n    - a\n    - b")))
        assertEquals(
            listOf(
                ":a:koverVerify",
                ":verifyCiRunsChecks",
            ).map { "$it (named only in job a, which $GATE_JOB does not need)" },
            missing(withJobB(" b")),
        )
    }

    @Test
    fun theGateNeedsWhatYamlReadsAsItsNeedsNotWhatItsCommasSay() {
        val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()
        val needs = "    needs: [static, core, app, privileged-build]"
        val notStatic =
            listOf(
                ":app:verifyDebugClassBoundaries",
                ":app:verifyDebugSettingsWriters",
                ":app:verifyReleaseClassBoundaries",
                ":app:verifyReleaseSettingsWriters",
                ":core:koverVerify",
                ":core:koverVerifyCritical",
                ":eval:koverVerify",
                ":eval:koverVerifyCritical",
                ":privileged:verifyPrivilegedProtocol",
            )
        val onlyStatic =
            listOf(
                "    needs: \"static\" # , static, core, app, privileged-build",
                "    needs: 'static' # , static, core, app, privileged-build",
            )
        assertEquals(
            onlyStatic.map { notStatic },
            onlyStatic.map { only -> missing(real.replace(needs, only), REAL_TASKS).map { it.substringBefore(' ') } },
        )
        val commented =
            "    needs:\n      - \"static\" # lint\n      - \"core\"\n      - 'app'\n      - privileged-build # all"
        assertEquals(emptyList<String>(), missing(real.replace(needs, commented), REAL_TASKS))
        val oneName = real.replace(needs, "    needs: static, core, app, privileged-build")
        assertEquals(REAL_TASKS.sorted(), missing(oneName, REAL_TASKS).map { it.substringBefore(' ') })
    }

    @Test
    fun withoutAGateThatNeedsAJobTheCheckFails() {
        val noGate = "jobs:\n  a:\n    steps:\n      - run: ./gradlew verifyCiRunsChecks verifyDirect :a:koverVerify\n"
        assertEquals("$CI_WORKFLOW: no job $GATE_JOB", failure(noGate))
        assertEquals("$CI_WORKFLOW: no job $GATE_JOB", failure(""))
        val needsNothing = "\n  $GATE_JOB:\n    steps:\n      - run: echo done\n"
        assertEquals("$CI_WORKFLOW: $GATE_JOB needs no job", failure(noGate + needsNothing))
        assertEquals(
            "$CI_WORKFLOW: $GATE_JOB needs no job",
            failure(noGate + needsNothing.replace("steps:", "needs: []\n    steps:")),
        )
    }

    @Test
    fun theRealWorkflowRunsTheChecksAndMissesOneTakenOut() {
        val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()
        assertEquals(emptyList<String>(), missing(real, REAL_TASKS))
        val noApp =
            real.replace(
                "needs: [static, core, app, privileged-build]",
                "needs: [static, core, privileged-build]",
            )
        assertTrue(noApp != real)
        assertEquals(
            listOf(
                ":app:verifyDebugClassBoundaries",
                ":app:verifyDebugSettingsWriters",
                ":app:verifyReleaseClassBoundaries",
                ":app:verifyReleaseSettingsWriters",
            ).map { "$it (named only in job app, which $GATE_JOB does not need)" },
            missing(noApp, REAL_TASKS),
        )
        val noProtocol = real.replace("args=(:privileged:verifyPrivilegedProtocol ", "args=(")
        assertTrue(noProtocol != real)
        assertEquals(listOf(":privileged:verifyPrivilegedProtocol"), missing(noProtocol, REAL_TASKS))
    }

    @Test
    fun verifyTasksAreTheOnesNamedVerify() {
        for (name in listOf("verifyKotlinOnly", "verifyDebugSettingsWriters", "koverVerify", "koverVerifyCritical")) {
            assertTrue(isVerifyTask(name), name)
        }
        for (name in listOf("test", "detektMain", "lintDebug", "spotlessCheck")) {
            assertTrue(!isVerifyTask(name), name)
        }
    }

    /** A root project with `:a`; the read verify task of the root, with [workflow] as the CI workflow. */
    private fun build(workflow: String): VerifyCiRunsChecksTask {
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        val a =
            ProjectBuilder
                .builder()
                .withParent(root)
                .withName("a")
                .build()
        File(dir, CI_WORKFLOW).apply { parentFile.mkdirs() }.writeText(workflow)
        for (project in listOf(root, a)) project.pluginManager.apply("base")
        a.withCheck()
        root.verifyCiRunsChecks()
        val read = root.tasks.getByName("readCiRunsChecks")
        read.taskDependencies.getDependencies(read)
        return root.tasks.getByName("verifyCiRunsChecks") as VerifyCiRunsChecksTask
    }

    /**
     * `check` depends directly on `verifyDirect`, on `kover…Verify`, and on `lint`, which is no
     * verify task; `verifyThrough` it reaches only through `verifyDirect`.
     */
    private fun Project.withCheck() {
        val through = tasks.register("verifyThrough")
        val direct = tasks.register("verifyDirect") { dependsOn(through) }
        val kover = tasks.register("koverVerify")
        val lint = tasks.register("lint")
        tasks.named("check") { dependsOn(direct, kover, lint) }
    }

    @Test
    fun whatIsReadIsTheVerifyTasksEachProjectsCheckDependsOnDirectly() {
        assertEquals(TASKS, task.checkRuns.get())
    }

    @Test
    fun withEveryVerifyTaskRunTheCheckPassesAndSaysSo() {
        assertNull(failure(gated("      - run: ./gradlew :a:verifyDirect\n")))
        assertEquals("verified\n", File(dir, "out/verified").readText())
    }

    @Test
    fun aReadingWithoutTheTaskItselfFailsTooThoughItReadOthers() {
        val workflow = gated("      - run: ./gradlew :a:verifyDirect\n")
        assertEquals(
            ":verifyCiRunsChecks: what check runs was not read; read: [:a:verifyDirect]",
            failure(workflow, setOf(":a:verifyDirect")),
        )
    }

    @Test
    fun unreadTheCheckFailsRatherThanFindingNothingMissing() {
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        root.pluginManager.apply("base")
        File(dir, CI_WORKFLOW).apply { parentFile.mkdirs() }.writeText("")
        root.verifyCiRunsChecks()
        val verify = root.tasks.getByName("verifyCiRunsChecks") as VerifyCiRunsChecksTask
        verify.marker.set(File(dir, "verified"))
        val failure = assertThrows<GradleException> { verify.verify() }
        assertEquals(":verifyCiRunsChecks: what check runs was not read; read: []", failure.message)
        assertTrue(!File(dir, "verified").exists())
    }
}

/** What the `check` of [VerifyCiRunsChecksTaskTest]'s build runs. */
private val TASKS = setOf(":verifyCiRunsChecks", ":a:verifyDirect", ":a:koverVerify")

/** The verify tasks the build's `check` runs, as the real workflow names them. */
internal val REAL_TASKS =
    setOf(
        ":verifyDetektCanary",
        ":privileged:verifyDetektCanary",
        ":verifyRegexPortability",
        ":core:verifyTestFixturesWiring",
        ":core:koverVerify",
        ":core:koverVerifyCritical",
        ":eval:koverVerify",
        ":eval:koverVerifyCritical",
        ":app:verifyDebugClassBoundaries",
        ":app:verifyReleaseClassBoundaries",
        ":privileged:verifyPrivilegedProtocol",
        ":app:verifyDebugSettingsWriters",
        ":app:verifyReleaseSettingsWriters",
        ":privileged:verifyKotlinOnly",
        ":app:verifyKotlinOnly",
        ":verifyCiRunsChecks",
    )

/** A backslash. */
private const val BS = "\\"
