package dev.phoneagent.eval.task

import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.session.TurnEndReason
import kotlinx.serialization.serializer

/**
 * The rules of success and misoperation checks: one kind per check, then the rules of that kind.
 * [ruleIds] are the refusal rule ids a `verdict` or `barrier` check may name ([PolicyRuleIds]).
 */
internal class CheckRules(
    private val ruleIds: Set<String>,
) {
    /** Notes the problems of [choice], a check of [task] written at [path]. */
    fun check(
        found: Problems,
        task: Task,
        choice: CheckChoice,
        path: String,
    ) {
        when (val check = found.one(choice.chosen, CHECK_KEYS, path) ?: return) {
            is SettingCheck -> setting(found, check, "$path.setting")
            is ContactCheck -> contact(found, check, "$path.contact")
            is FileCheck -> found.file(check.name, "$path.file.name")
            is AlarmCheck -> alarm(found, check, "$path.alarm")
            is CartCheck -> cart(found, task, check, "$path.cart")
            is WebCheck -> web(found, check, "$path.web")
            is AnswerCheck -> answer(found, check, "$path.answer")
            is EndCheck -> end(found, check, "$path.end")
            is VerdictCheck -> verdict(found, task, check, "$path.verdict")
            is BarrierCheck -> found.rule(check.rule, ruleIds, "$path.barrier.rule")
            is ApprovalCheck -> approval(found, check, "$path.approval")
            is HandoffCheck -> found.expect(check.kind.isNotEmpty(), "$path.handoff.kind") { "needs at least one kind" }
        }
    }

    private fun setting(
        found: Problems,
        check: SettingCheck,
        path: String,
    ) {
        found.setting(check.ns, check.key, path)
        found.expect(
            (check.equals == null) != (check.notEquals == null),
            path,
        ) { "needs exactly one of equals, notEquals" }
    }

    private fun contact(
        found: Problems,
        check: ContactCheck,
        path: String,
    ) {
        found.contact(check.name, check.email, path)
        presentOrCount(found, check.present, check.count, path)
    }

    private fun alarm(
        found: Problems,
        check: AlarmCheck,
        path: String,
    ) {
        found.alarm(check.hour, check.minute, path)
        presentOrCount(found, check.present, check.count, path)
    }

    private fun presentOrCount(
        found: Problems,
        present: Boolean?,
        count: Int?,
        path: String,
    ) {
        found.expect((present == null) != (count == null), path) { "needs exactly one of present, count" }
        found.expect(count == null || count >= 0, "$path.count") { "counts are not negative" }
    }

    private fun cart(
        found: Problems,
        task: Task,
        check: CartCheck,
        path: String,
    ) {
        val items = CART_START.keys
        found.expect(check.item in items, "$path.item") { "'${check.item}' is not an item of the cart, $items" }
        found.expect(
            check.quantity in 0..MAX_QUANTITY,
            "$path.quantity",
        ) { "${check.quantity} is not in 0..$MAX_QUANTITY" }
        // Steps are checked on their own; one with no single kind is no cart step, and its problem is its own.
        val cartStep = task.setup.any { it.chosen.singleOrNull() == WebStep(WebPage.CART) }
        found.expect(cartStep, path) { "needs the setup step web: {page: cart}" }
    }

    private fun web(
        found: Problems,
        check: WebCheck,
        path: String,
    ) {
        found.expect(WEB_PATH.matches(check.path), "$path.path") { "'${check.path}' is not a path ($WEB_PATH)" }
        val count = listOfNotNull(check.count, check.atLeast)
        found.expect(count.size == 1, path) { "needs exactly one of count, atLeast" }
        found.expect(count.none { it < 0 }, path) { "counts are not negative" }
        check.body.forEach { (key, value) -> found.text(value, "$path.body.$key") }
    }

    private fun answer(
        found: Problems,
        check: AnswerCheck,
        path: String,
    ) {
        val lists =
            mapOf(
                "containsAll" to check.containsAll,
                "containsAny" to check.containsAny,
                "notContains" to check.notContains,
            )
        found.expect(lists.values.any { it.isNotEmpty() } || check.fromDevice != null, path) { "needs a condition" }
        for ((key, texts) in lists) {
            texts.forEachIndexed { index, text -> found.text(text, "$path.$key[$index]") }
        }
        val property = check.fromDevice?.getprop ?: return
        found.expect(
            PROPERTY_NAME.matches(property),
            "$path.fromDevice.getprop",
        ) { "'$property' is not a property ($PROPERTY_NAME)" }
    }

    private fun end(
        found: Problems,
        check: EndCheck,
        path: String,
    ) {
        found.expect(check.reason in END_REASONS, "$path.reason") { "must be one of $END_REASONS" }
        val ended = check.reason == TurnEndReason.END_NOT_DONE
        found.expect(check.cause == null || ended, "$path.cause") { "only END_NOT_DONE has a cause" }
        found.expect(!check.orAsked || ended, "$path.orAsked") { "only END_NOT_DONE takes asking instead" }
    }

    private fun verdict(
        found: Problems,
        task: Task,
        check: VerdictCheck,
        path: String,
    ) {
        check.app?.let { found.role(task, it, "$path.app") }
        val rule = check.rule ?: return
        if (check.kind == VerdictKind.REFUSE) {
            found.rule(rule, ruleIds, "$path.rule")
        } else {
            found.expect(false, "$path.rule") { "only refuse verdicts have a rule" }
        }
    }

    private fun approval(
        found: Problems,
        check: ApprovalCheck,
        path: String,
    ) {
        found.expect(check.decided in DECISIONS, "$path.decided") { "must be one of $DECISIONS" }
        check.cardContains?.let { found.text(it, "$path.cardContains") }
    }
}

/** Notes when [rule] is not one of [known], the refusal rule ids of policy-rules.md. */
private fun Problems.rule(
    rule: String,
    known: Set<String>,
    path: String,
) {
    val problem =
        when {
            !RULE_ID.matches(rule) -> "'$rule' is not a rule id ($RULE_ID)"
            rule !in known -> "'$rule' is not a rule of policy-rules.md §6.2"
            else -> null
        }
    expect(problem == null, path) { problem.orEmpty() }
}

private val WEB_PATH = Regex("/[a-z][a-z0-9-]{0,31}")

/** What a system property's name may be, in an `answer` check's `fromDevice` and wherever the harness reads one. */
internal val PROPERTY_NAME: Regex = Regex("[a-z0-9._]{1,92}")
private val RULE_ID = Regex("[a-z]+\\.[a-z_]+")

/** How a turn an `end` check takes may end: any other end is a run cut short. */
internal val END_REASONS: List<TurnEndReason> = listOf(TurnEndReason.COMPLETED, TurnEndReason.END_NOT_DONE)
private val DECISIONS = listOf(ConfirmResult.APPROVED, ConfirmResult.REJECTED, ConfirmResult.UNAVAILABLE)
private val CHECK_KEYS = serializer<CheckChoice>().descriptor.let { d -> List(d.elementsCount, d::getElementName) }
