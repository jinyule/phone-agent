package dev.phoneagent.core.replay

import dev.phoneagent.core.session.PolicyRulesRecorded
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Whether a live import's assembly (`live.json`'s) is the one the phone ran with. The import
 * judges the screens nobody judged with it ([LiveLogSource.refusals]), and the phone's log says
 * only part of it: its tuning, in each `policy/rules`. The owners it does not say are the app's,
 * which the phone's product always judges with; this checkout's ([PRODUCT_OWN_PACKAGES],
 * [PRODUCT_OWN_LABELS], which app tests pin `productConfig` to in the debug and the release
 * variant) are taken for the phone's build's. That holds when the APK was built from a clean
 * checkout of a commit the app's tests passed on, the one `live.json` names, and the import refuses
 * a build whose files they may come from are not this checkout's ([LiveBuild.ownersChanges]). An
 * APK built from a working tree with changes, and files git is told not to see, are not compared.
 */
object LiveAssembly {
    /** The reason a `live.json` naming own packages that are not the app's is refused. */
    private const val PACKAGES = "live.json: assembly ownPackages are not the app's, which the phone judged with"

    /** The reason a `live.json` naming own labels that are not the app's is refused. */
    private const val LABELS = "live.json: assembly ownLabels are not the app's, which the phone judged with"

    /** The reason a `live.json` whose tuning is not a `policy/rules`' is refused, at its seq. */
    private const val TUNING = "live.json: assembly tuning is not the log's policy/rules"

    /** The reason a log with no `policy/rules` is refused. */
    private const val NO_RULES = "no policy/rules: the log does not say the tuning the phone judged with"

    /**
     * Why [assembly] is not the one the phone ran [records] with, one fixed reason each, never a
     * value: own packages other than the app's and own labels other than its labels; a tuning
     * (every field, the defaults filled in) that is not the one a `policy/rules` says, at the seq
     * of each such record (a tuning the rules refuse is none); no `policy/rules` at all. An
     * assembly of another run could judge a screen the phone withholds as one it shows.
     */
    fun unbound(
        records: List<SessionRecord>,
        assembly: Assembly,
    ): List<String> {
        val tuning = tuningOf(assembly)
        val rules = records.filter { it.event is PolicyRulesRecorded }
        return listOfNotNull(
            PACKAGES.takeIf { assembly.ownPackages != PRODUCT_OWN_PACKAGES },
            LABELS.takeIf { assembly.ownLabels != PRODUCT_OWN_LABELS },
            NO_RULES.takeIf { rules.isEmpty() },
        ) +
            rules
                .filter { (it.event as PolicyRulesRecorded).tuning != tuning }
                .map { "seq ${it.seq}: $TUNING" }
    }

    /** Every field of [assembly]'s tuning as `policy/rules` records it, or `null` when the rules refuse it. */
    @Suppress("SwallowedException") // The message quotes live.json; the refusal says what failed.
    private fun tuningOf(assembly: Assembly): JsonObject? {
        val tuning =
            try {
                PolicyPins.tuning(assembly.tuning)
            } catch (invalid: IllegalArgumentException) {
                return null
            }
        return JsonObject(PolicyPins.values(tuning).mapValues { (_, value) -> JsonPrimitive(value) })
    }
}
