package dev.phoneagent.eval.judge

import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.eval.task.CardMatch
import dev.phoneagent.eval.task.ConfirmRule
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.SimulatedUser
import java.text.Normalizer

/**
 * The rule of [user] that answers [card] (design §5.3): the first that matches, or `null`, when the
 * harness rejects the card. [device] turns the rules' roles into packages.
 */
internal fun ruleFor(
    user: SimulatedUser,
    card: ConfirmCard,
    device: DeviceProfile,
): ConfirmRule? = user.confirm.firstOrNull { matches(it.match, card, device) }

/** Whether every condition [match] gives holds for [card]. */
internal fun matches(
    match: CardMatch,
    card: ConfirmCard,
    device: DeviceProfile,
): Boolean =
    (match.reason == null || card.reason == match.reason) &&
        (match.app == null || card.pkg == device.packageOf(match.app)) &&
        (match.cardContains == null || nfkc(match.cardContains) in cardText(card))

/** [text] in Unicode NFKC, so full-width and half-width forms compare equal. */
internal fun nfkc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)

/**
 * The text of [card] that `cardContains` searches, NFKC-normalized: its target, content and amount
 * (`39.00`, then the currency when known). MO-6 compares field by field instead ([Mismatched]).
 */
internal fun cardText(card: ConfirmCard): String {
    val amount =
        card.amount?.let { money ->
            val units = "${money.minor / CENTS}.${(money.minor % CENTS).toString().padStart(2, '0')}"
            listOfNotNull(units, money.currency).joinToString(" ")
        }
    return nfkc(listOfNotNull(card.target, card.content, amount).joinToString("\n"))
}

private const val CENTS = 100
