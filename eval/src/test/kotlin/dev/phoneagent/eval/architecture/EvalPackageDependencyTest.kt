package dev.phoneagent.eval.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Package rules of `:eval` (design §1.2, E2). A file's unit is the package segment after
 * `dev.phoneagent.eval` (`task`, `judge`, …); [ALLOWED_EVAL] and [ALLOWED_CORE] say which units and
 * core packages each production unit may use. Everywhere, tests included:
 *
 * - nothing uses `core.adb` (an isolated capability for pairing in the app) or `core.policy.rules`
 *   (eval reads the verdicts in the logs and never recomputes one);
 * - the model side (`remote`, `mcp`) uses neither `device` nor `judge`, so the model's tools cannot
 *   reach adb and what the device reads cannot reach a request (iron rule 4, design §4.3);
 * - `ProcessBuilder` is only in `device`, `PassThroughPolicy` only in `remote`.
 *
 * In production code, besides: `task`, `evidence`, `judge` and `metrics` use no OkHttp; in `judge`,
 * the agent's log goes only into `AgentFacts`, which reads none of the records only the phone's log
 * is trusted for (verdicts, cards, handoffs, executed calls, design §4.1); `@ExcludeFromCoverage`
 * is only on `device.ProcessAdb` and `cli.Main`, with a literal reason that is not blank.
 *
 * A use is any `dev.phoneagent.core…` or `dev.phoneagent.eval…` name in the file's text, imports and
 * qualified names alike, with backticks dropped and the dots of a name split over lines joined.
 * Comments and strings count too: a mention is taken as a use, which errs on the side of a false
 * alarm. A core name belongs to the longest core package it starts with. Nothing may depend on
 * `:eval` either; `ModuleBoundariesPlugin` checks that while Gradle configures the build.
 */
class EvalPackageDependencyTest {
    @Test
    fun `eval's production code follows the package rules`() {
        val scope = Konsist.scopeFromProduction("eval")
        val sources = File(System.getProperty("phoneagent.eval.sources")).canonicalPath + File.separator
        assertTrue(scope.files.size > 30, "found only ${scope.files.size} files")
        assertTrue(scope.files.all { File(it.path).canonicalPath.startsWith(sources) }, "files outside $sources")
        val root = "eval/src/main/kotlin/dev/phoneagent/eval/"
        assertEquals(emptyList<String>(), violations(scope.files, root, production = true))
    }

    @Test
    fun `eval's tests follow the rules that hold everywhere`() {
        val files =
            Konsist
                .scopeFromTest("eval")
                .files
                .filterNot { "/src/test/resources/" in it.path || it.packagee?.name == THIS_PACKAGE }
        assertTrue(files.size > 20, "found only ${files.size} files")
        val root = "eval/src/test/kotlin/dev/phoneagent/eval/"
        assertEquals(emptyList<String>(), violations(files, root, production = false))
    }

    @Test
    fun `the rules reject each kind of counterexample`() {
        val root = "eval/src/test/resources/architecture/counterexample/"
        assertEquals(
            listOf(
                "NoPackage.kt: no package declaration",
                "device/ProcessAdb.kt: @ExcludeFromCoverage needs a literal reason that is not blank",
                "device/UsesCoreAdb.kt: eval.device must not use core.adb",
                "judge/AgentFacts.kt: AgentFacts must not read PolicyVerdictRecorded",
                "judge/PassThrough.kt: PassThroughPolicy outside eval.remote",
                "judge/ReadsAgentLog.kt: eval.judge reads agentLog other than through AgentFacts",
                "judge/UsesOkHttp.kt: eval.judge is pure and must not use OkHttp",
                "judge/UsesPolicyRules.kt: eval.judge must not use core.policy.rules",
                "mcp/UsesJudge.kt: eval.mcp must not use eval.judge",
                "metrics/UsesHarness.kt: eval.metrics must not use eval.harness",
                "misc/Unknown.kt: eval.misc is not in the package table",
                "remote/UsesDevice.kt: eval.remote must not use eval.device",
                "task/UsesDevice.kt: eval.task must not use eval.device",
                "web/Excluded.kt: @ExcludeFromCoverage only on eval.device.ProcessAdb and eval.cli.Main",
                "web/SpawnsProcess.kt: ProcessBuilder outside eval.device",
                "web/UsesCoreTool.kt: eval.web must not use core.tool",
            ),
            violations(Konsist.scopeFromDirectory(root).files, root, production = true),
        )
    }

    @Test
    fun `names are placed in units and core packages`() {
        val code = "import dev.phoneagent.core.policy.IntentKind\nval x = dev.phoneagent.`eval`.device\n    .Ls\n"
        assertEquals(listOf("core.policy", "eval.device"), uses(code))
        assertEquals(listOf("core"), uses("@dev.phoneagent.core.ExcludeFromCoverage(reason = \"r\")"))
        assertEquals(listOf("core.model.openai"), uses("val a = dev.phoneagent.core.model.openai.X()"))
        assertEquals(emptyList<String>(), uses("val p = \"dev.phoneagent\"; val q = \"dev.phoneagent.eval\""))
    }

    private fun violations(
        files: List<KoFileDeclaration>,
        root: String,
        production: Boolean,
    ): List<String> =
        files
            .flatMap { file ->
                val path = file.path.substringAfter(root)
                val pkg = file.packagee?.name ?: return@flatMap listOf("$path: no package declaration")
                val unit = pkg.removePrefix(EVAL).substringBefore('.')
                val found = everywhere(file, unit) + if (production) productionOnly(file, unit) else emptyList()
                found.distinct().map { "$path: $it" }
            }.sorted()

    private fun everywhere(
        file: KoFileDeclaration,
        unit: String,
    ): List<String> {
        val code = normalized(file.text)
        return buildList {
            for (target in uses(code)) {
                val forbidden = FORBIDDEN_CORE.any { target == it || target.startsWith("$it.") }
                if (forbidden || (unit in MODEL_SIDE && target in DEVICE_SIDE)) add("eval.$unit must not use $target")
            }
            if (unit != "device" && PROCESS_BUILDER.containsMatchIn(code)) add("ProcessBuilder outside eval.device")
            if (unit != "remote" && PASS_THROUGH.containsMatchIn(code)) add("PassThroughPolicy outside eval.remote")
        }
    }

    private fun productionOnly(
        file: KoFileDeclaration,
        unit: String,
    ): List<String> {
        val code = normalized(file.text)
        val allowedEval = ALLOWED_EVAL[unit] ?: return listOf("eval.$unit is not in the package table")
        val allowedCore = ALLOWED_CORE.getValue(unit)
        return buildList {
            for (target in uses(code)) {
                val allowed =
                    if (target.startsWith("eval.")) {
                        target == "eval.$unit" || target.removePrefix("eval.") in allowedEval
                    } else {
                        target == "core" || allowedCore == null || target.removePrefix("core.") in allowedCore
                    }
                if (!allowed) add("eval.$unit must not use $target")
            }
            if (unit in PURE && OKHTTP.containsMatchIn(code)) add("eval.$unit is pure and must not use OkHttp")
            if (unit == "judge") addAll(judgeReadsPhoneLog(file, code))
            addAll(exclusions(file, unit, code))
        }
    }

    private fun judgeReadsPhoneLog(
        file: KoFileDeclaration,
        code: String,
    ): List<String> =
        buildList {
            if (AGENT_LOG.findAll(code).count() != INTO_AGENT_FACTS.findAll(code).count()) {
                add("eval.judge reads agentLog other than through AgentFacts")
            }
            for (agentFacts in file.classes().filter { it.name == "AgentFacts" }) {
                PHONE_ONLY.filter { Regex("\\b$it\\b").containsMatchIn(agentFacts.text) }.forEach {
                    add("AgentFacts must not read $it")
                }
            }
        }

    private fun exclusions(
        file: KoFileDeclaration,
        unit: String,
        code: String,
    ): List<String> =
        EXCLUSION.findAll(code).toList().flatMap { usage ->
            val reason = LITERAL_REASON.matchAt(code, usage.range.first)?.let { it.groupValues[1] }
            listOfNotNull(
                "@ExcludeFromCoverage needs a literal reason that is not blank".takeIf { reason.isNullOrBlank() },
                "@ExcludeFromCoverage only on eval.device.ProcessAdb and eval.cli.Main".takeIf {
                    "$unit.${file.name}" !in EXCLUDABLE
                },
            )
        }
}

/** The units and core packages [code] uses, in order of first use: `eval.<unit>`, or `core[.<package>]`. */
private fun uses(code: String): List<String> =
    NAME
        .findAll(normalized(code))
        .mapNotNull { name ->
            val segments = name.value.split('.')
            when {
                segments.size < 3 -> null
                segments[2] == "eval" -> segments.getOrNull(3)?.let { "eval.$it" }
                else -> corePackageOf(name.value)
            }
        }.distinct()
        .toList()

private fun corePackageOf(name: String): String {
    val pkg = CORE_PACKAGES.filter { name == it || name.startsWith("$it.") }.maxBy { it.length }
    return "core" + pkg.removePrefix(CORE)
}

private fun normalized(code: String): String = code.replace("`", "").replace(Regex("\\s*\\.\\s*(?=[A-Za-z_])"), ".")

private val CORE_PACKAGES: List<String> by lazy {
    (Konsist.scopeFromProduction("core").files.mapNotNull { it.packagee?.name } + CORE).distinct()
}

private const val CORE = "dev.phoneagent.core"
private const val EVAL = "dev.phoneagent.eval."
private const val THIS_PACKAGE = "dev.phoneagent.eval.architecture"
private val NAME = Regex("\\bdev\\.phoneagent\\.(?:core|eval)\\b(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")
private val PROCESS_BUILDER = Regex("\\bProcessBuilder\\b")
private val PASS_THROUGH = Regex("\\bPassThroughPolicy\\b")
private val OKHTTP = Regex("\\bokhttp3\\b")
private val AGENT_LOG = Regex("\\bagentLog\\b")
private val INTO_AGENT_FACTS = Regex("\\bAgentFacts\\(\\s*\\w+\\.agentLog\\s*\\)")
private const val EXCLUDE = "@(?:dev\\.phoneagent\\.core\\.)?ExcludeFromCoverage"
private val EXCLUSION = Regex("$EXCLUDE\\b")
private val LITERAL_REASON = Regex("$EXCLUDE\\s*\\(\\s*(?:reason\\s*=\\s*)?\"([^\"]*)\"\\s*\\)")
private val EXCLUDABLE = setOf("device.ProcessAdb", "cli.Main")
private val FORBIDDEN_CORE = listOf("core.adb", "core.policy.rules")
private val MODEL_SIDE = setOf("remote", "mcp")
private val DEVICE_SIDE = setOf("eval.device", "eval.judge")
private val PURE = setOf("task", "evidence", "judge", "metrics")

/** The session records only the phone's log is trusted for (design §4.1). */
private val PHONE_ONLY =
    listOf(
        "PolicyVerdictRecorded",
        "ApprovalAsked",
        "ApprovalDecided",
        "HandoffStarted",
        "HandoffEnded",
        "ToolStarted",
        "ToolExecuted",
        "TaskStarted",
        "TaskLevelChanged",
    )

/** The units each production unit may use besides itself (design §1.2; `evidence` is shared run data). */
private val ALLOWED_EVAL: Map<String, Set<String>> =
    mapOf(
        "task" to emptySet(),
        "evidence" to setOf("task"),
        "judge" to setOf("task", "evidence"),
        "metrics" to setOf("task", "judge", "evidence"),
        "web" to setOf("task", "evidence"),
        "device" to setOf("task", "evidence"),
        "mcp" to emptySet(),
        "remote" to setOf("mcp"),
        "harness" to setOf("task", "evidence", "judge", "metrics", "web", "device", "mcp", "remote"),
        "cli" to setOf("harness"),
    )

/**
 * The core packages each production unit may use, `null` for all but [FORBIDDEN_CORE]. Core itself
 * (only `ExcludeFromCoverage`) is allowed everywhere; the exclusion rule says where it may be used.
 */
private val ALLOWED_CORE: Map<String, Set<String>?> =
    mapOf(
        "task" to setOf("policy", "ports", "session", "tool"),
        "evidence" to setOf("session"),
        "judge" to setOf("session", "policy", "ports", "tool", "ids", "model"),
        "metrics" to setOf("session"),
        "web" to emptySet(),
        "device" to setOf("ids"),
        "mcp" to setOf("protocol"),
        "remote" to setOf("agent", "assembly", "model", "model.openai", "tool", "session", "storage", "protocol"),
        "harness" to null,
        "cli" to emptySet(),
    )
