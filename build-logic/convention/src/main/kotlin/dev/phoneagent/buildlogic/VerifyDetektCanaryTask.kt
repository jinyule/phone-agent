package dev.phoneagent.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads detekt's checkstyle report for the canary sources and fails if any expected rule
 * produced no finding, i.e. the configuration (or the classpath it resolves types against)
 * silently stopped enforcing it. A rule given with text must have a finding whose message holds
 * that text: one rule with several entries (each forbidden method, say) is checked entry by entry.
 * A line `!<rule> <path>` is the opposite: it fails if the rule has a finding in a file whose path
 * holds `<path>`, which pins where a rule must not look (its includes and excludes).
 */
@CacheableTask
abstract class VerifyDetektCanaryTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val report: RegularFileProperty

    /**
     * One rule id per line, optionally followed by a space and text one of its findings' messages
     * must hold, or `!`, a rule id and a path none of its findings may be in; blank lines and `#`
     * comments are ignored.
     */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val expectedRules: RegularFileProperty

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun verify() {
        val lines =
            expectedRules
                .get()
                .asFile
                .readLines()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .toSortedSet()
        if (lines.isEmpty()) throw GradleException("expected-rules.txt lists no rules")

        val errors =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(report.get().asFile)
                .getElementsByTagName("error")
        val fired =
            (0 until errors.length).map {
                val attributes = errors.item(it).attributes
                Finding(
                    rule = attributes.getNamedItem("source").nodeValue.substringAfterLast('.'),
                    message = attributes.getNamedItem("message")?.nodeValue.orEmpty(),
                    file =
                        errors
                            .item(it)
                            .parentNode.attributes
                            .getNamedItem("name")
                            .nodeValue,
                )
            }

        val (absent, present) = lines.partition { it.startsWith("!") }
        val misplaced =
            absent.filter { line ->
                val rule = line.removePrefix("!").substringBefore(' ')
                val path = line.substringAfter(' ', "").trim()
                if (path.isEmpty()) throw GradleException("expected-rules.txt: '$line' names no path")
                fired.any { it.rule == rule && path in it.file.replace('\\', '/') }
            }
        if (misplaced.isNotEmpty()) {
            throw GradleException("detekt canary: these rules fire where they must not: $misplaced.")
        }
        val missing = present.filter { line -> fired.none { it.matches(line) } }
        if (missing.isNotEmpty()) {
            val canary =
                expectedRules
                    .get()
                    .asFile.parentFile.name
            throw GradleException(
                "detekt canary: these rules no longer fire on config/detekt/$canary: $missing. " +
                    "Fix config/detekt/detekt.yml, the detekt classpath, or the canary source " +
                    "so every listed rule is enforced.",
            )
        }
        marker.get().asFile.writeText(lines.joinToString("\n", postfix = "\n"))
    }

    /** One finding of the report: its rule id, message and file. */
    private data class Finding(
        val rule: String,
        val message: String,
        val file: String,
    ) {
        /** Whether this is what [line] of expected-rules.txt expects: its rule, and its text when given. */
        fun matches(line: String): Boolean {
            val text = line.substringAfter(' ', "").trim()
            return rule == line.substringBefore(' ') && text in message
        }
    }
}
