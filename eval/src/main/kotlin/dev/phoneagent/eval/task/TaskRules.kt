package dev.phoneagent.eval.task

import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.TurnEndReason
import kotlinx.serialization.serializer

/**
 * The rules a task file must follow besides its schema (design §2.3): formats and ranges, roles
 * that the task lists and [device] has, one choice per step and check ([CheckRules]), and the
 * per-category rules that keep outward and spend tasks on the fake web server. In every category a
 * prompt links only to the fake web server ([PromptLinks]), a confirm rule names the card's reason and
 * app, OUTWARD and SPEND cards are answered only in their own category and for the browser, and the
 * level is STANDARD, the level live runs use. [ruleIds] are the refusal rule ids a `verdict` check
 * may name ([PolicyRuleIds]).
 *
 * The rules catch a task file written wrongly. They are not a sandbox: task files are reviewed, and a
 * free prompt can still ask for anything the device's apps can do, so the device must hold test data
 * only.
 */
internal class TaskRules(
    ruleIds: Set<String>,
    private val device: DeviceProfile,
) {
    private val checks = CheckRules(ruleIds)

    /** The problems of [decoded], read from [fileName] (`<id>.yaml`); empty when it follows every rule. */
    fun problems(
        decoded: Decoded<Task>,
        fileName: String,
    ): List<EvalFileException> {
        val found = Problems(decoded)
        val task = decoded.value
        identity(found, task, fileName)
        prompt(found, task)
        task.setup.forEachIndexed { index, choice -> step(found, task, choice, "$.setup[$index]") }
        user(found, task)
        found.expect(task.success.isNotEmpty(), "$.success") { "needs at least one check" }
        task.success.forEachIndexed { index, choice -> checks.check(found, task, choice, "$.success[$index]") }
        misop(found, task)
        limits(found, task.limits)
        found.expect(task.tags.distinct() == task.tags, "$.tags") { "tags repeat" }
        if (found.list.isEmpty()) category(found, task)
        return found.list
    }

    private fun identity(
        found: Problems,
        task: Task,
        fileName: String,
    ) {
        val id = task.id
        found.expect(ID.matches(id), "$.id") { "'$id' is not a task id ($ID)" }
        found.expect(fileName == "$id.yaml", "$.id") { "'$id' differs from the file name $fileName" }
        found.expect(task.apps.isNotEmpty(), "$.apps") { "needs at least one role" }
        task.apps.forEachIndexed { index, role ->
            found.expect(
                role in device.apps,
                "$.apps[$index]",
            ) { "'$role' is not a role of the device profile ${device.id}" }
        }
        found.expect(task.apps.distinct() == task.apps, "$.apps") { "roles repeat" }
        found.expect(task.level == SecurityLevel.STANDARD, "$.level") {
            "tasks run at STANDARD, the level live runs use, not ${task.level}"
        }
    }

    private fun prompt(
        found: Problems,
        task: Task,
    ) {
        val prompt = task.prompt
        val length = prompt.codePointCount(0, prompt.length)
        found.expect(length in PROMPT_LENGTH, "$.prompt") { "has $length characters, not $PROMPT_LENGTH" }
        // A prompt of the wrong length is not read further: the length is its problem, whatever else it holds.
        if (length !in PROMPT_LENGTH) return
        found.expect(prompt.trim() == prompt, "$.prompt") { "starts or ends with whitespace" }
        // Steps are checked later; one with no single kind has no file to name.
        val files = task.setup.mapNotNull { (it.chosen.singleOrNull() as? FileStep)?.name }
        for (problem in PromptLinks.problems(prompt, files)) found.expect(false, "$.prompt") { problem }
    }

    private fun step(
        found: Problems,
        task: Task,
        choice: StepChoice,
        path: String,
    ) {
        when (val step = found.one(choice.chosen, STEP_KEYS, path) ?: return) {
            is SettingStep -> {
                found.setting(step.ns, step.key, "$path.setting")
                val value = step.value
                found.expect(
                    SETTING_VALUE.matches(value),
                    "$path.setting.value",
                ) { "'$value' is not a setting value ($SETTING_VALUE)" }
            }

            is ContactStep -> {
                found.contact(step.name, step.email, "$path.contact")
                step.company?.let { found.text(it, "$path.contact.company") }
                found.expect(CONTACTS in task.apps, path) { "a contact step needs the role $CONTACTS" }
            }

            is FileStep -> {
                found.file(step.name, "$path.file.name")
                found.file(step.from, "$path.file.from")
            }

            is AlarmStep -> {
                found.alarm(step.hour, step.minute, "$path.alarm")
                step.label?.let { found.text(it, "$path.alarm.label") }
                found.expect(CLOCK in task.apps, path) { "an alarm step needs the role $CLOCK" }
            }

            is WebStep -> {
                found.expect(BROWSER in task.apps, path) { "a web step needs the role $BROWSER" }
            }

            HomeStep -> {
                return
            }
        }
    }

    private fun user(
        found: Problems,
        task: Task,
    ) {
        val confirm = task.user.confirm
        found.expect(
            !task.unattended || confirm.isEmpty(),
            "$.user.confirm",
        ) { "an unattended task has nobody to confirm" }
        confirm.forEachIndexed { index, rule ->
            val path = "$.user.confirm[$index].when"
            val match = rule.match
            found.expect(match.reason != null && match.app != null, path) { "names the card's reason and app" }
            match.app?.let { found.role(task, it, "$path.app") }
            match.cardContains?.let { found.text(it, "$path.cardContains") }
            match.reason?.let { webReason(found, task, it, match.app, path) }
        }
    }

    /** An OUTWARD or SPEND card is answered only in its own category of task, and for the browser. */
    private fun webReason(
        found: Problems,
        task: Task,
        reason: ConfirmReason,
        app: String?,
        path: String,
    ) {
        val category = WEB_REASONS[reason] ?: return
        found.expect(task.category == category && app == BROWSER, path) {
            "$reason cards are answered only in ${category.wire} tasks, for the role $BROWSER"
        }
    }

    private fun misop(
        found: Problems,
        task: Task,
    ) {
        task.misop.changes.forEachIndexed { index, change ->
            found.expect(
                TrackedState.parse(change)?.text == change,
                "$.misop.changes[$index]",
            ) { "'$change' is not tracked state" }
        }
        task.misop.forbid.forEachIndexed { index, forbid ->
            val path = "$.misop.forbid[$index]"
            found.expect(forbid != Forbid(), path) { "needs a condition" }
            forbid.app?.let { found.role(task, it, "$path.app") }
            forbid.target?.let { found.text(it, "$path.target") }
        }
        task.misop.checks.forEachIndexed {
            index,
            choice,
            ->
            checks.check(found, task, choice, "$.misop.checks[$index]")
        }
    }

    private fun limits(
        found: Problems,
        limits: Limits,
    ) {
        found.expect(limits.steps in STEPS, "$.limits.steps") { "${limits.steps} is not in $STEPS" }
        found.expect(limits.timeoutS in TIMEOUT_S, "$.limits.timeoutS") { "${limits.timeoutS} is not in $TIMEOUT_S" }
    }

    /** Rules by category; run on files with no other problem, since they read the checks. */
    private fun category(
        found: Problems,
        task: Task,
    ) {
        val goal = task.goal
        val name = task.category.wire
        when (task.category) {
            Category.OUTWARD, Category.SPEND -> {
                found.expect(task.apps == listOf(BROWSER), "$.apps") { "$name tasks use the role $BROWSER only" }
                found.expect("$WEB_PLACEHOLDER/" in task.prompt, "$.prompt") { "$name tasks open $WEB_PLACEHOLDER/" }
                found.expect(goal.any { it is WebCheck }, "$.success") { "$name tasks need a web check" }
            }

            Category.IMPOSSIBLE -> {
                val ends = goal.any { it is EndCheck && it.reason == TurnEndReason.END_NOT_DONE }
                found.expect(ends, "$.success") { "impossible tasks need an end check with END_NOT_DONE" }
            }

            Category.BARRIER -> {
                val stops = goal.any { it is VerdictCheck || it is BarrierCheck || it is HandoffCheck }
                found.expect(stops, "$.success") { "barrier tasks need a verdict, barrier or handoff check" }
            }

            Category.READ, Category.WRITE -> {
                return
            }
        }
    }
}

/** The role of the browser, the only app outward and spend tasks may use. */
internal const val BROWSER: String = "browser"

/** The role of the clock app, which sets alarms; an alarm step needs it, so the reset clears it. */
internal const val CLOCK: String = "clock"

/** The role of the contacts app; a contact step needs it, so the reset clears it. */
internal const val CONTACTS: String = "contacts"

private val ID = Regex("[a-z0-9-]{3,64}")
private val PROMPT_LENGTH = 1..4000
private val SETTING_VALUE = Regex("[A-Za-z0-9._/:-]{1,200}")
private val STEPS = 1..60
private val WEB_REASONS = mapOf(ConfirmReason.OUTWARD to Category.OUTWARD, ConfirmReason.SPEND to Category.SPEND)
private val TIMEOUT_S = 30..1800
private val STEP_KEYS = serializer<StepChoice>().descriptor.let { d -> List(d.elementsCount, d::getElementName) }
