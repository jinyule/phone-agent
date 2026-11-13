package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenDiff
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.CompactionEnded
import dev.phoneagent.core.session.CompactionOutcome
import dev.phoneagent.core.session.CompactionPrune
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionSamples
import dev.phoneagent.core.session.SurfaceOp
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.session.deriveMessages
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tool.putScreenPart
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private val tap = UiAction.Tap(Target.Ref(ElementRef("e7")))

/** What the port returns for a move that read back [screen] with a diff against [base] (none when `null`). */
private fun moved(
    screen: String?,
    base: String?,
) = ActionOutcome(
    ActionOutcome.Status.Ok,
    ActionOutcome.Effect.CHANGED,
    screen?.let { Screens.snapshot(it, emptyList()) },
    base?.let { ScreenDiff(SnapshotId(it)) },
)

/**
 * [resultPrunes] and [pruneResults]: which parts of which tool results become placeholders, from
 * the log alone, and what the model then reads.
 */
class ResultPrunesTest {
    private val texts = PruneTexts()
    private val screenGone = Part.Text(texts.screenOmitted)
    private val imageGone = Part.Text(texts.imageOmitted)
    private val png = Part.Image(SessionSamples.blob, "image/png", 10, 20)
    private val boxed = Part.Text("附图：带编号框的截图。")

    /** Results with their judgments, appended as a session log; [pruneResults] appends here too. */
    private class Log : StepLog {
        val records = mutableListOf<SessionRecord>()

        override val taskId = TaskId("t")

        override suspend fun records() = records.toList()

        override suspend fun appendRuntimeContext(parts: List<Part>) = error("unused")

        override suspend fun append(
            event: SessionEvent,
            surfaceOp: SurfaceOp,
            sources: List<Long>,
        ): SessionRecord = SessionRecord(records.size + 1L, 0, event, surfaceOp).also { records += it }

        fun add(
            event: SessionEvent,
            surfaceOp: SurfaceOp = SurfaceOp.Append,
        ): Long = SessionRecord(records.size + 1L, 0, event, surfaceOp).also { records += it }.seq

        /**
         * Call [call]'s [result], after its read of the screen it names judged [judged] (none
         * when `null`) and, when [base] is given, after its tap with a diff against [base];
         * returns the result's seq.
         */
        fun answer(
            call: String,
            result: ToolResult,
            judged: JudgmentOutcome? = JudgmentOutcome.SHOWN,
            base: String? = null,
        ): Long {
            val screen = shownBy(result)
            base?.let { add(ScreenActed(ToolCallId(call), SnapshotId(it), tap, moved(screen, it))) }
            if (screen != null && judged != null) {
                val rule = if (judged == JudgmentOutcome.WITHHELD) ScreenJudged.HAND_OFF else null
                add(ScreenJudged(ToolCallId(call), SnapshotId(screen), JudgmentPurpose.TOOL, judged, rule))
            }
            return add(ToolResultRecorded(ToolCallId(call), "t", result))
        }
    }

    /** A result showing [screen] as [form] in the text at [part] of [content]. */
    private fun result(
        screen: String?,
        form: ScreenForm?,
        part: Int,
        vararg content: Part,
    ): ToolResult =
        ToolResult(
            ToolStatus.OK,
            content.toList(),
            buildJsonObject {
                screen?.let { put(ToolResult.SCREEN, it) }
                form?.let { putScreenPart(part, it) }
            },
        )

    private fun observed(screen: String) = result(screen, ScreenForm.PAGE, 0, Part.Text("screen $screen"), boxed, png)

    private fun tapped(
        screen: String,
        form: ScreenForm = ScreenForm.DIFF,
    ) = result(screen, form, 1, Part.Text("已点击 @e7。"), Part.Text("screen $screen"))

    private fun prunes(
        log: Log,
        config: PruneConfig = PruneConfig(),
    ) = resultPrunes(log.records, config).associate { it.seq to it.parts }

    @Test
    fun `screenshots past the latest ones become one placeholder with their note, the page stays`() {
        val log = Log()
        val seqs = (1..4).map { log.answer("c$it", observed("s$it")) }
        val screens = PruneConfig(keepScreens = 20)
        assertEquals(mapOf(seqs[0] to listOf(Part.Text("screen s1"), imageGone)), prunes(log, screens))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, screens.copy(keepImages = 4)), "all kept")
    }

    @Test
    fun `an image takes no note along when the text before it is the screen part, an image or nothing`() {
        val log = Log()
        val afterScreen =
            log.answer("c1", result("s1", ScreenForm.PAGE, 1, Part.Text("done"), Part.Text("screen s1"), png))
        val first = log.answer("c2", result("s2", ScreenForm.PAGE, 1, png, Part.Text("screen s2")))
        val noScreen = Part.Text("（没读到屏）")
        val twice = log.answer("c3", result(null, ScreenForm.NOTE, 0, noScreen, Part.Text("两张"), png, png))
        assertEquals(
            mapOf(
                afterScreen to listOf(Part.Text("done"), Part.Text("screen s1"), imageGone),
                first to listOf(imageGone, Part.Text("screen s2")),
                twice to listOf(noScreen, imageGone, png),
            ),
            prunes(log, PruneConfig(keepImages = 1)),
        )
        log.answer("c4", ToolResult(ToolStatus.OK, listOf(png)))
        assertEquals(
            listOf(noScreen, imageGone, imageGone),
            prunes(log, PruneConfig(keepImages = 1))[twice],
            "both old",
        )
    }

    @Test
    fun `a result without a screen part loses only its images, its texts stay`() {
        val log = Log()
        // An observe from before B1: the page and the frame's note in one text, no screen part.
        val page = Part.Text("screen s1 · com.example · agent 屏\n@e1 按钮 \"发送\"\n附图：带编号框的截图。")
        val old =
            ToolResult(
                ToolStatus.OK,
                listOf(page, png),
                buildJsonObject {
                    put(ToolResult.SCREEN, "s1")
                    put("imageAttached", true)
                },
            )
        val oldSeq = log.answer("c1", old)
        val plain = log.answer("c2", ToolResult(ToolStatus.OK, listOf(Part.Text("看图"), png)))
        log.answer("c3", observed("s3"))
        val expected = mapOf(oldSeq to listOf(page, imageGone), plain to listOf(Part.Text("看图"), imageGone))
        assertEquals(expected, prunes(log, PruneConfig(keepImages = 1)))
    }

    @Test
    fun `images the user sent are neither pruned nor counted`() {
        val log = Log()
        log.add(UserMessage(UserMessageKind.USER, listOf(Part.Text("看这张"), png)))
        (1..3).forEach { log.answer("c$it", observed("s$it")) }
        log.add(UserMessage(UserMessageKind.USER, listOf(png)))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log))
    }

    @Test
    fun `screens past the latest ones become the placeholder, the result's other texts stay`() {
        val log = Log()
        val seqs = (1..5).map { log.answer("c$it", tapped("s$it", ScreenForm.PAGE)) }
        val gone = listOf(Part.Text("已点击 @e7。"), screenGone)
        assertEquals(mapOf(seqs[0] to gone, seqs[1] to gone), prunes(log))
        assertEquals(mapOf(seqs[0] to gone), prunes(log, PruneConfig(keepScreens = 4)))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 5)), "all kept")
    }

    @Test
    fun `diffs keep every screen back to the page they read against`() {
        val log = Log()
        val page = log.answer("c1", observed("s1"))
        val diffs = (2..5).map { log.answer("c$it", tapped("s$it"), base = "s${it - 1}") }
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log), "the page the diffs read against")
        log.answer("c6", tapped("s6", ScreenForm.PAGE))
        assertEquals(
            emptyMap<Long, List<Part>>(),
            prunes(log),
            "the kept diffs before the new page still read against s1",
        )
        log.answer("c7", tapped("s7"), base = "s6")
        log.answer("c8", tapped("s8"), base = "s7")
        val gone = listOf(Part.Text("已点击 @e7。"), screenGone)
        assertEquals(mapOf(page to listOf(screenGone, boxed, png)) + diffs.associateWith { gone }, prunes(log))
    }

    @Test
    fun `a kept diff planned on a screen older than the anchor keeps what that screen reads against`() {
        val log = Log()
        val p1 = log.answer("c1", observed("s1"))
        val d2 = log.answer("c2", tapped("s2"), base = "s1")
        val d3 = log.answer("c3", tapped("s3"), base = "s2")
        val p4 = log.answer("c4", observed("s4"))
        // A tap by coordinates planned on s2 (only refs must name the newest screen).
        val d5 = log.answer("c5", tapped("s5"), base = "s2")
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)), "keep 1")
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log), "keep 3")
        log.answer("c6", observed("s6"))
        log.answer("c7", tapped("s7"), base = "s6")
        val gone = listOf(Part.Text("已点击 @e7。"), screenGone)
        val page = listOf(screenGone, boxed, png)
        val older = mapOf(p1 to page, d2 to gone, d3 to gone, p4 to page, d5 to gone)
        assertEquals(older, prunes(log, PruneConfig(keepScreens = 1)), "keep 1 after a new page")
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log), "keep 3 after a new page: s5 is among the latest three")
    }

    @Test
    fun `a screen kept for a later diff keeps what it reads against in turn`() {
        // p1, d2(s1), p3, p4, d5(s1), p6, d7(s4): d7 keeps p4, and so d5, which keeps p1.
        val log = Log()
        log.answer("c1", tapped("s1", ScreenForm.PAGE))
        log.answer("c2", tapped("s2"), base = "s1")
        log.answer("c3", tapped("s3", ScreenForm.PAGE))
        log.answer("c4", tapped("s4", ScreenForm.PAGE))
        log.answer("c5", tapped("s5"), base = "s1")
        log.answer("c6", tapped("s6", ScreenForm.PAGE))
        log.answer("c7", tapped("s7"), base = "s4")
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)))
    }

    @Test
    fun `a diff whose base no earlier screen text shows needs only itself`() {
        val log = Log()
        val first = log.answer("c1", observed("s1"))
        log.answer("c2", observed("s2"))
        log.answer("c3", tapped("s3"), base = "s0")
        assertEquals(setOf(first), prunes(log, PruneConfig(keepScreens = 1)).keys)
    }

    @Test
    fun `a diff whose base the log does not name keeps every screen before it`() {
        for (move in listOf(false, true)) {
            val log = Log()
            log.answer("c1", observed("s1"))
            log.answer("c2", observed("s2"))
            if (move) log.add(ScreenActed(ToolCallId("c3"), SnapshotId("s2"), tap, moved("s3", null)))
            log.answer("c3", tapped("s3"))
            assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)), "a move: $move")
        }
    }

    @Test
    fun `a launch's diff reads against its base too`() {
        for (base in listOf("s1", "s2")) {
            val log = Log()
            val first = log.answer("c1", observed("s1"))
            log.answer("c2", tapped("s2", ScreenForm.PAGE))
            log.add(ScreenLaunched(ToolCallId("c3"), LaunchTarget.App("com.example.chat"), moved("s3", base)))
            log.answer("c3", tapped("s3"))
            val expected = if (base == "s1") emptySet() else setOf(first)
            assertEquals(expected, prunes(log, PruneConfig(keepScreens = 1)).keys, "against $base")
        }
    }

    /**
     * Pages of s1, s2 and s3; then c4 moves twice, from s1 to s4 with a diff against s1 and from s3
     * to s5 with one against s3, and its result shows [screen] as a diff. The pages' seqs.
     */
    private fun Log.movedTwice(screen: String): List<Long> {
        val pages = (1..3).map { answer("c$it", tapped("s$it", ScreenForm.PAGE)) }
        add(ScreenActed(ToolCallId("c4"), SnapshotId("s1"), tap, moved("s4", "s1")))
        add(ScreenActed(ToolCallId("c4"), SnapshotId("s3"), tap, moved("s5", "s3")))
        answer("c4", tapped(screen))
        return pages
    }

    @Test
    fun `a result showing the first of its call's moves reads against that move's base`() {
        val log = Log()
        log.movedTwice("s4")
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)), "s4 reads against s1")
    }

    @Test
    fun `a result showing the last of its call's moves reads against that move's base`() {
        val log = Log()
        val (p1, p2) = log.movedTwice("s5")
        val gone = listOf(Part.Text("已点击 @e7。"), screenGone)
        assertEquals(mapOf(p1 to gone, p2 to gone), prunes(log, PruneConfig(keepScreens = 1)), "s5 reads against s3")
    }

    @Test
    fun `a result showing a screen none of its call's moves read back keeps every screen before it`() {
        val log = Log()
        log.movedTwice("s6")
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)), "s6's base is not known")
    }

    @Test
    fun `a move that read nothing back is passed over`() {
        val log = Log()
        (1..3).forEach { log.answer("c$it", tapped("s$it", ScreenForm.PAGE)) }
        log.add(ScreenActed(ToolCallId("c4"), SnapshotId("s1"), tap, moved("s4", "s1")))
        log.add(ScreenActed(ToolCallId("c4"), SnapshotId("s4"), tap, moved(null, null)))
        log.answer("c4", tapped("s4"))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)), "s4 reads against s1")
    }

    @Test
    fun `a withheld page is no anchor, the latest page the model saw stays`() {
        for (judged in listOf(JudgmentOutcome.WITHHELD, null)) {
            val log = Log()
            log.answer("c1", tapped("s1", ScreenForm.PAGE))
            log.answer("c2", tapped("s2"), base = "s1")
            log.answer("c3", tapped("s3", ScreenForm.PAGE), judged)
            log.answer("c4", tapped("s4", ScreenForm.PAGE), judged)
            assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)), "$judged")
        }
    }

    @Test
    fun `without a page the model saw every screen stays`() {
        val log = Log()
        (1..5).forEach { log.answer("c$it", tapped("s$it"), base = "s${it - 1}") }
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 1)))
    }

    @Test
    fun `a note that no screen was read and a result without a screen part are not screens`() {
        val log = Log()
        val note = log.answer("c1", result(null, ScreenForm.NOTE, 1, Part.Text("没有做成。"), Part.Text("（没读到屏）")))
        val plain = log.answer("c2", ToolResult.ok("screen s0 的旧写法"))
        val page = log.answer("c3", tapped("s3", ScreenForm.PAGE))
        log.answer("c4", tapped("s4", ScreenForm.PAGE))
        log.answer("c5", result(null, ScreenForm.NOTE, 1, Part.Text("没有做成。"), Part.Text("（没读到屏）")))
        val pruned = prunes(log, PruneConfig(keepScreens = 1))
        assertEquals(setOf(page), pruned.keys)
        assertFalse(note in pruned.keys || plain in pruned.keys)
    }

    @Test
    fun `a result pruned before is pruned again from its own content, and only when it changes`() {
        val log = Log()
        val first = log.answer("c1", observed("s1"))
        (2..4).forEach { log.answer("c$it", observed("s$it")) }
        log.add(CompactionPrune(listOf(Part.Text("screen s1"), imageGone)), SurfaceOp.Replace(first, first))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepScreens = 20)), "already as kept")
        assertEquals(mapOf(first to listOf(screenGone, imageGone)), prunes(log))
        log.add(CompactionPrune(listOf(screenGone, imageGone)), SurfaceOp.Replace(first, first))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log), "the latest prune is what the model reads")
    }

    @Test
    fun `a larger keep after a smaller one puts nothing back`() =
        runTest {
            val log = Log()
            (1..4).forEach { log.answer("c$it", observed("s$it")) }
            assertTrue(
                log.pruneResults(CompactionTrigger.PRESSURE, 1_000, PruneConfig(keepImages = 1, keepScreens = 1)),
            )
            val view = deriveMessages(log.records)
            assertEquals(emptyList<ResultPrune>(), resultPrunes(log.records, PruneConfig()), "keep 3 after keep 1")
            assertFalse(
                log.pruneResults(CompactionTrigger.OVERFLOW, null, PruneConfig(keepImages = 20, keepScreens = 20)),
            )
            assertEquals(view, deriveMessages(log.records), "what the model reads is unchanged")
        }

    @Test
    fun `placeholders stay as written, and what the current keep adds joins them`() {
        val log = Log()
        val seqs = (1..4).map { log.answer("c$it", observed("s$it")) }
        val old = PruneTexts("（旧的界面占位）", "（旧的截图占位）")
        val images = PruneConfig(keepImages = 2, keepScreens = 20, texts = old)
        for ((seq, parts) in prunes(log, images)) log.add(CompactionPrune(parts), SurfaceOp.Replace(seq, seq))
        assertEquals(
            emptyMap<Long, List<Part>>(),
            prunes(log, PruneConfig(keepImages = 2, keepScreens = 20)),
            "new texts",
        )
        val oldImage = Part.Text(old.imageOmitted)
        assertEquals(
            mapOf(
                seqs[0] to listOf(screenGone, oldImage),
                seqs[1] to listOf(screenGone, oldImage),
                seqs[2] to listOf(screenGone, boxed, png),
            ),
            prunes(log, PruneConfig(keepImages = 3, keepScreens = 1)),
            "the screens a smaller keepScreens adds, the images keepImages 2 took",
        )
    }

    @Test
    fun `a text an earlier prune left out stays out, whatever the rules for notes say now`() {
        val log = Log()
        // Before B1 an observe's page and its note were one text, which an earlier prune took for the image's note.
        val old =
            ToolResult(
                ToolStatus.OK,
                listOf(Part.Text("screen s1 整页\n附图："), png),
                buildJsonObject { put(ToolResult.SCREEN, "s1") },
            )
        val seq = log.answer("c1", old)
        log.answer("c2", observed("s2"))
        log.add(CompactionPrune(listOf(imageGone)), SurfaceOp.Replace(seq, seq))
        assertEquals(emptyMap<Long, List<Part>>(), prunes(log, PruneConfig(keepImages = 20)))
    }

    @Test
    fun `a compaction writes its start, a prune per result and its end, and the model reads the placeholders`() =
        runTest {
            val log = Log()
            (1..4).forEach { log.answer("c$it", observed("s$it")) }
            val before = log.records.size
            assertTrue(log.pruneResults(CompactionTrigger.PRESSURE, 150_000, PruneConfig()))
            val written = log.records.drop(before)
            assertEquals(
                listOf(
                    CompactionStarted(CompactionTrigger.PRESSURE, 150_000),
                    CompactionPrune(listOf(screenGone, imageGone)),
                    CompactionEnded(CompactionOutcome.COMPLETED),
                ),
                written.map { it.event },
            )
            assertEquals(SurfaceOp.Replace(2, 2), written[1].surfaceOp)
            val first = deriveMessages(log.records).first()
            assertEquals(
                Message(
                    Role.TOOL,
                    listOf(Part.ToolResult(ToolCallId("c1"), listOf(screenGone, imageGone), isError = false)),
                ),
                first,
            )
        }

    @Test
    fun `with nothing to prune the compaction is skipped`() =
        runTest {
            val log = Log()
            log.answer("c1", observed("s1"))
            assertFalse(log.pruneResults(CompactionTrigger.OVERFLOW, null, PruneConfig()))
            assertEquals(
                listOf(CompactionStarted(CompactionTrigger.OVERFLOW, null), CompactionEnded(CompactionOutcome.SKIPPED)),
                log.records.drop(2).map { it.event },
            )
        }

    @Test
    fun `the configuration and the placeholders are checked when built`() {
        for (bad in listOf(0, PruneConfig.MAX_KEEP + 1)) {
            assertEquals(
                "keepImages must be in 1..20, got $bad",
                runCatching { PruneConfig(keepImages = bad) }.exceptionOrNull()?.message,
            )
            assertEquals(
                "keepScreens must be in 1..20, got $bad",
                runCatching { PruneConfig(keepScreens = bad) }.exceptionOrNull()?.message,
            )
        }
        PruneConfig(keepImages = 1, keepScreens = PruneConfig.MAX_KEEP)
        PruneConfig(keepImages = PruneConfig.MAX_KEEP, keepScreens = 1)
        assertEquals(
            "screenOmitted must not be blank",
            runCatching { PruneTexts(screenOmitted = " ") }.exceptionOrNull()?.message,
        )
        assertEquals(
            "imageOmitted must not be blank",
            runCatching { PruneTexts(imageOmitted = "") }.exceptionOrNull()?.message,
        )
    }
}
