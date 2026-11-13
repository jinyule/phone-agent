package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.session.CompactionEnded
import dev.phoneagent.core.session.CompactionOutcome
import dev.phoneagent.core.session.CompactionPrune
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SurfaceOp
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult

/**
 * What client-side pruning of old tool results keeps (phase1 §7.2, model-layer §5);
 * [withClientPruning] gives [PressurePrune] and [OverflowPrune] the same one, so both trim to the
 * same view. Validated on construction, so a bad value fails where the configuration is loaded.
 *
 * Everything else of a pruned result stays: its status, effect, failure and refusal lines, the
 * loop's notes, its call id. Only tool results are pruned; images the user sent stay.
 *
 * @property keepImages screenshots in tool results kept as they are, counting from the latest,
 *   1..[MAX_KEEP]. Older ones become [PruneTexts.imageOmitted], together with their note (in a
 *   result with a screen part, the text right before an image unless that text is the screen
 *   part). A result without a screen part (written before screen parts existed, or about no
 *   screen) has only its images replaced, its texts stay. At least one: the latest image is the
 *   one the model just asked for.
 * @property keepScreens screen texts (`ToolResult.SCREEN_PART` holding a page or a diff) kept as they
 *   are, counting from the latest, 1..[MAX_KEEP]; and every one back to the latest page whose screen
 *   the model saw (a withheld page is no base: the model saw nothing of it), and further back to
 *   what every kept diff reads against. A diff lists what changed since the screen its action was
 *   planned on (`ScreenDiff.base` of the call's `screen/action` or `screen/launch` that read back
 *   the screen the result shows, the last such one; the runtime shows a diff only when that base is
 *   the latest screen the model saw ([RecordingScreen])), which may be older than the screen before
 *   it (a withheld one); that screen's text, when a diff, reads against its own base in turn, down
 *   to a page. A diff whose base the log does not name, or none of whose call's moves read back its
 *   screen, keeps every screen before it.
 *   Older ones become [PruneTexts.screenOmitted]. A note that no screen was read
 *   (`ScreenForm.NOTE`) is short and says to observe: never pruned, never counted. Three by
 *   default, like the images: one step acts on the latest screen, and the two before it show how
 *   the last actions changed it; the anchor keeps whatever page the diffs read against, older
 *   screens' refs need a fresh observation anyway, and a `brief` page is up to about 3 500
 *   characters, so three stay small against 60 % of any window pruning starts at.
 * @property texts the placeholders.
 */
public data class PruneConfig(
    val keepImages: Int = DEFAULT_KEEP,
    val keepScreens: Int = DEFAULT_KEEP,
    val texts: PruneTexts = PruneTexts(),
) {
    init {
        require(keepImages in 1..MAX_KEEP) { "keepImages must be in 1..$MAX_KEEP, got $keepImages" }
        require(keepScreens in 1..MAX_KEEP) { "keepScreens must be in 1..$MAX_KEEP, got $keepScreens" }
    }

    /** Limits. */
    public companion object {
        /** Images and screens kept by default. */
        public const val DEFAULT_KEEP: Int = 3

        /** The most images or screens one may keep. */
        public const val MAX_KEEP: Int = 20
    }
}

/**
 * The placeholders pruning puts where it removed content; model-visible, so changes need the golden
 * files updated in the same change (AGENTS.md §5). The defaults are Chinese. Each is a whole text
 * part of its own.
 *
 * @property screenOmitted stands for an old result's screen text.
 * @property imageOmitted stands for an old screenshot and its note.
 */
public data class PruneTexts(
    val screenOmitted: String = "（较早的界面内容已省略；编号以后面最近的一屏为准）",
    val imageOmitted: String = "（较早的截图已省略；要看现在的画面再 phone_observe）",
) {
    init {
        require(screenOmitted.isNotBlank()) { "screenOmitted must not be blank" }
        require(imageOmitted.isNotBlank()) { "imageOmitted must not be blank" }
    }
}

/** One `compaction/prune`: from now on the tool result at [seq] shows [parts]. */
internal data class ResultPrune(
    val seq: Long,
    val parts: List<Part>,
)

/**
 * The prunes that bring every tool result of [records] to what [config] keeps, in log order: one
 * per result whose content in the model view (its latest `compaction/prune`, else its own) differs
 * from what it should show, built from its own content each time.
 *
 * Only ever more is pruned: what a result should show is what its view already replaced, as it
 * shows it, together with what [config] would replace now (the placeholders already there ∪ the
 * current target). So a later prune with a larger keep, another [PruneConfig] after a resume, or
 * other placeholder texts never put content back or rewrite a placeholder. Both halves come from
 * the log alone (the view from its `compaction/prune` records), so the request is still derived
 * from the log.
 */
internal fun resultPrunes(
    records: List<SessionRecord>,
    config: PruneConfig,
): List<ResultPrune> {
    val recorded =
        records.mapNotNull { record ->
            (record.event as? ToolResultRecorded)?.let { record.seq to it }
        }
    val results = recorded.map { (seq, result) -> seq to result.result }
    val shown = HashMap<Long, List<Part>>()
    for (record in records) {
        // A prune always replaces a single record (SessionInvariants).
        (record.event as? CompactionPrune)?.let { shown[(record.surfaceOp as SurfaceOp.Replace).startSeq] = it.parts }
    }
    val images =
        results.flatMap { (seq, result) ->
            result.content.indices
                .filter { result.content[it] is Part.Image }
                .map { seq to it }
        }
    val oldImages = images.dropLast(config.keepImages).groupBy({ it.first }, { it.second })
    val oldScreens = oldScreens(recorded, records, config.keepScreens)
    return results.mapNotNull { (seq, result) ->
        val view = shown[seq] ?: result.content
        val oldScreen = result.screenPart.takeIf { seq in oldScreens }
        val parts = pruned(result, replaced(result, view), oldImages[seq].orEmpty().toSet(), oldScreen, config.texts)
        if (parts == view) null else ResultPrune(seq, parts)
    }
}

/**
 * What [view], [result]'s content as an earlier prune left it, already replaced, by index into the
 * content: the placeholder it shows there, or `null` where it shows nothing (a note taken along
 * with its image). A prune keeps the content's order: a part equal to the next one of the view is
 * kept; another text, unless the screen part, is a note left out; any other part, an image or the
 * screen part, became the next part of the view.
 */
private fun replaced(
    result: ToolResult,
    view: List<Part>,
): Map<Int, Part?> {
    val replaced = HashMap<Int, Part?>()
    var at = 0
    for ((index, part) in result.content.withIndex()) {
        val shown = view.getOrNull(at)
        when {
            shown == part -> {
                at++
            }

            part is Part.Text && index != result.screenPart -> {
                replaced[index] = null
            }

            else -> {
                replaced[index] = shown
                at++
            }
        }
    }
    return replaced
}

/**
 * The seqs (first of each pair) of the [results] whose screen text is older than the latest [keep],
 * than the latest page of a screen the model saw, and than what each kept one reads against, as
 * [records] tell.
 */
private fun oldScreens(
    results: List<Pair<Long, ToolResultRecorded>>,
    records: List<SessionRecord>,
    keep: Int,
): Set<Long> {
    val seen = seenScreens(records).mapTo(HashSet()) { it.value }
    val moves = moves(records)
    val screens =
        results.filter { (_, recorded) ->
            recorded.result.screenForm == ScreenForm.PAGE ||
                recorded.result.screenForm == ScreenForm.DIFF
        }
    val shown = screens.map { (_, recorded) -> shownBy(recorded.result) }
    val needs = IntArray(screens.size)
    for ((index, screen) in screens.withIndex()) {
        val (_, recorded) = screen
        // The diff is the one of the move that read back the screen the result shows.
        val base = moves[recorded.callId]?.lastOrNull { it.after?.id?.value == shown[index] }?.diff?.base
        needs[index] = need(index, recorded.result.screenForm, base, shown, needs)
    }
    val anchor =
        screens.indices.lastOrNull { index ->
            screens[index].second.result.screenForm == ScreenForm.PAGE && shown[index] in seen
        }
    val latest = minOf(screens.size - keep, anchor ?: 0).coerceAtLeast(0)
    // Downwards, so a screen kept for a later diff brings in what it reads against in turn.
    val kept =
        screens.indices.reversed().fold(latest) { start, index ->
            if (index < start) start else minOf(start, needs[index])
        }
    return screens.take(kept).mapTo(HashSet()) { it.first }
}

/**
 * The index of the earliest screen text the one at [index] (of [form]) needs to be read: itself
 * for a page; for a diff against [base], what the latest earlier screen text showing [base] needs
 * ([needs], filled up to [index]); itself when none shows it (nothing kept here would help); 0,
 * every screen, when [base] is not known. [shown] is the screen each screen text names.
 */
private fun need(
    index: Int,
    form: ScreenForm?,
    base: SnapshotId?,
    shown: List<String?>,
    needs: IntArray,
): Int {
    val before = base?.let { shown.subList(0, index).lastIndexOf(it.value) }
    return when {
        form == ScreenForm.PAGE -> index
        before == null -> 0
        before < 0 -> index
        else -> needs[before]
    }
}

/** The outcomes of each call's moves (`screen/action`, `screen/launch`), by call, in log order. */
private fun moves(records: List<SessionRecord>): Map<ToolCallId, List<ActionOutcome>> {
    val moves = HashMap<ToolCallId, MutableList<ActionOutcome>>()
    for (record in records) {
        val (callId, outcome) =
            when (val event = record.event) {
                is ScreenActed -> event.callId to event.outcome
                is ScreenLaunched -> event.callId to event.outcome
                else -> continue
            }
        moves.getOrPut(callId) { mutableListOf() } += outcome
    }
    return moves
}

/**
 * [result]'s content with what [before] already replaced left as it is, and the images at
 * [oldImages] (and their notes) and the screen part at [oldScreen] (`null` when it stays) replaced.
 */
private fun pruned(
    result: ToolResult,
    before: Map<Int, Part?>,
    oldImages: Set<Int>,
    oldScreen: Int?,
    texts: PruneTexts,
): List<Part> {
    val content = result.content
    val screen = result.screenPart
    // Only a result with a screen part has notes: before B1 an observe's page and its note were one text.
    val notes =
        oldImages
            .map { it - 1 }
            .filter { screen != null && it >= 0 && it != screen && content[it] is Part.Text }
            .toSet()
    return content.indices.mapNotNull { index ->
        when {
            index in notes -> null
            index in before -> before[index]
            index in oldImages -> Part.Text(texts.imageOmitted)
            index == oldScreen -> Part.Text(texts.screenOmitted)
            else -> content[index]
        }
    }
}

/**
 * Writes one compaction of [trigger] (phase1 §7.2): `compaction/start` with [inputTokens], a
 * `compaction/prune` with `Replace(n, n)` for each result [resultPrunes] gives, then
 * `compaction/end`, COMPLETED, or SKIPPED when there was nothing to prune. Returns whether it
 * pruned anything. A start without an end means it was cut off midway; the prunes written by then
 * stand, and [PressurePrune] finishes it in the next step.
 */
internal suspend fun StepLog.pruneResults(
    trigger: CompactionTrigger,
    inputTokens: Int?,
    config: PruneConfig,
): Boolean {
    append(CompactionStarted(trigger, inputTokens))
    val prunes = resultPrunes(records(), config)
    for (prune in prunes) append(CompactionPrune(prune.parts), SurfaceOp.Replace(prune.seq, prune.seq))
    append(CompactionEnded(if (prunes.isEmpty()) CompactionOutcome.SKIPPED else CompactionOutcome.COMPLETED))
    return prunes.isNotEmpty()
}
