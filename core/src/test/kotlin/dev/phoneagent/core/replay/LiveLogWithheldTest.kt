package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A live import of a log with a screen withheld from the model (`screen/judged` WITHHELD) is
 * refused: the phone logs that screen in full, and a fixture made from the log would keep its text,
 * the most sensitive screens there are (a bank app's balance, say). A log is a session scripted on
 * the JVM, recorded as an authored fixture and pulled as the phone writes it ([pulledFixture]), the
 * withheld screen's text in it, or, for the shapes of the judgments, a fixture's records with
 * judgments appended. The refusal names each withheld judgment's seq, never the text, and comes
 * before the session runs on the JVM, so not even a staged copy of the fixture is written.
 */
@Timeout(120)
class LiveLogWithheldTest {
    @TempDir
    lateinit var temp: Path

    private fun gitleaks(): Path {
        val script = temp.resolve("gitleaks")
        if (!script.exists()) {
            script.writeText("#!/bin/sh\nexit 0\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    /** [scenario] recorded on the JVM as an authored fixture, then pulled as a phone's log. */
    private fun pulled(scenario: AuthoredScenario): Path {
        val fixture = temp.resolve("authored").resolve(scenario.name)
        runTest { SessionRecorder.record(this, scenario, fixture, temp.resolve("authored-work"), gitleaks()) }
        return pulledFixture(temp, fixture)
    }

    private fun records(dir: Path): List<SessionRecord> =
        SessionCodec().read(dir.resolve(ReplayFiles.SESSION).readText().toByteArray()).records

    /** The seqs of the `screen/judged` WITHHELD records of [records]. */
    private fun withheld(records: List<SessionRecord>): List<Long> =
        records.filter { (it.event as? ScreenJudged)?.outcome == JudgmentOutcome.WITHHELD }.map { it.seq }

    /** Whether [screen] shows the bank app's text. */
    private fun holdsMarker(screen: ScreenSnapshot?): Boolean = screen?.elements.orEmpty().any { it.name == MARKER }

    /** Why [LiveLogSource.load] refused [dir], or `"loaded"` when it did not. */
    private fun refusal(dir: Path): String =
        try {
            LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the test checks.
            refused.message.orEmpty()
        }

    @Test
    fun `a screen the model observed withheld, logged in full, is not imported`() {
        val dir = pulled(OBSERVED)
        val records = records(dir)
        val seqs = withheld(records)
        assertEquals(1, seqs.size, "the log withholds the bank app's screen once")
        assertTrue(
            records.any { holdsMarker((it.event as? ScreenObserved)?.snapshot) },
            "the phone logs the withheld screen in full",
        )
        val got = refusal(dir)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqs.single()}: $REASON", got)
        assertFalse(MARKER in got)
    }

    @Test
    fun `a screen read back after an action and withheld, logged in full, is not imported`() {
        val dir = pulled(TAPPED)
        val records = records(dir)
        val seqs = withheld(records)
        assertEquals(1, seqs.size, "the log withholds the bank app's screen once, and shows the chats")
        assertTrue(
            records.any { holdsMarker((it.event as? ScreenActed)?.outcome?.after) },
            "the phone logs the withheld read-back in full",
        )
        assertEquals(
            listOf("seq ${seqs.single()}: $REASON"),
            LiveLogSource.refusals(records),
            "one refusal, of the withheld judgment; the shown one is not refused",
        )
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqs.single()}: $REASON", refusal(dir))
    }

    private fun observeTap(): List<SessionRecord> =
        SessionCodec()
            .read(
                Tokens
                    .materializeSession(
                        SnapshotMode.fixtures
                            .resolve("observe-tap")
                            .resolve(ReplayFiles.SESSION)
                            .readText(),
                    ).toByteArray(),
            ).records

    /** The records of observe-tap with [events] appended. */
    private fun observeTapWith(vararg events: SessionEvent): List<SessionRecord> {
        val records = observeTap()
        return records + events.mapIndexed { i, event -> SessionRecord(records.size + 1L + i, 0, event) }
    }

    @Test
    fun `every withheld judgment is refused at its seq, whatever its rule, purpose and what follows`() {
        val first = observeTap().size + 1L
        val call = observeTap().firstNotNullOf { (it.event as? ToolCallRecorded)?.call?.id }
        val read = { id: String -> ScreenObserved(call, BANK.copy(id = SnapshotId(id))) }
        val judged = { id: String, outcome: JudgmentOutcome, purpose: JudgmentPurpose, rule: String? ->
            ScreenJudged(call, SnapshotId(id), purpose, outcome, rule, hint = null)
        }
        val withheld = { id: String, rule: String -> judged(id, JudgmentOutcome.WITHHELD, JudgmentPurpose.TOOL, rule) }
        val shown = { id: String -> judged(id, JudgmentOutcome.SHOWN, JudgmentPurpose.TOOL, null) }
        val refused = { seq: Long -> "seq $seq: $REASON" }
        val cells =
            mapOf(
                "withheld by a refusing rule" to
                    (observeTapWith(read("s91"), withheld("s91", FINANCE)) to listOf(refused(first + 1))),
                "only the read before a frame withheld" to (
                    observeTapWith(
                        read("s91"),
                        judged("s91", JudgmentOutcome.WITHHELD, JudgmentPurpose.FRAME_PRECHECK, FINANCE),
                    ) to listOf(refused(first + 1))
                ),
                "withheld as a confirm" to
                    (observeTapWith(read("s91"), withheld("s91", ScreenJudged.CONFIRM)) to listOf(refused(first + 1))),
                "withheld as a hand-off" to
                    (observeTapWith(read("s91"), withheld("s91", ScreenJudged.HAND_OFF)) to listOf(refused(first + 1))),
                "withheld, then another screen shown" to (
                    observeTapWith(read("s91"), withheld("s91", FINANCE), read("s92"), shown("s92")) to
                        listOf(refused(first + 1))
                ),
                "one screen withheld, then shown" to
                    (observeTapWith(read("s91"), withheld("s91", FINANCE), shown("s91")) to listOf(refused(first + 1))),
                "one screen shown, then withheld" to
                    (observeTapWith(read("s91"), shown("s91"), withheld("s91", FINANCE)) to listOf(refused(first + 2))),
                "two withheld, both" to (
                    observeTapWith(read("s91"), withheld("s91", FINANCE), read("s92"), withheld("s92", FINANCE)) to
                        listOf(refused(first + 1), refused(first + 3))
                ),
                "only shown" to (observeTapWith(read("s91"), shown("s91")) to emptyList()),
            )
        assertEquals(cells.mapValues { it.value.second }, cells.mapValues { LiveLogSource.refusals(it.value.first) })
    }

    private companion object {
        const val NAME = "bank-balance"
        const val FINANCE = "hard.finance_app"
        val KEYS = listOf("not-a-real-key")

        /** The text of the bank app's screen, synthetic. */
        const val MARKER = "活期余额 12345.67（合成）"

        /** The fixed reason of a withheld screen's refusal. */
        const val REASON =
            "screen/judged WITHHELD: the log keeps the full screen the model was not shown, and a live fixture " +
                "would keep it too"

        /** A bank app's account page: on the list of refused apps, withheld from the model. */
        val BANK: ScreenSnapshot =
            Screens
                .snapshot(
                    "s3",
                    listOf(
                        el("e1", ElementRole.TEXT, "我的账户", box(300, 40, 700, 80)),
                        el("e2", ElementRole.TEXT, MARKER, box(100, 200, 900, 260)),
                    ),
                ).copy(pkg = "com.icbc", activity = "com.icbc.activity.AccountActivity")

        /** A list of chats in WeChat, shown. */
        val CHATS: ScreenSnapshot =
            Screens.snapshot(
                "s2",
                listOf(
                    el("e1", ElementRole.TEXT, "微信", box(400, 40, 600, 80)),
                    el("e2", ElementRole.CONTAINER, "张三", box(0, 120, 999, 220), setOf(ElementState.CLICKABLE)),
                ),
            )

        private val INFO = AuthoredScenarios.model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS)

        /** Observes the bank app's page, which is withheld, and ends. */
        val OBSERVED: AuthoredScenario =
            AuthoredScenario(
                name = "withheld-observed",
                description = "An observe of a bank app's page is withheld from the model.",
                info = INFO,
                stimuli = listOf(AuthoredScenarios.followup("看看现在的屏幕")),
                replies = { model ->
                    model
                        .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                        .answers("这一屏按安全规则不能看。")
                },
                screens = { ScriptedScreen(BANK) },
            )

        /** Observes the chats, taps a row that opens the bank app's page, which is withheld, and ends. */
        val TAPPED: AuthoredScenario =
            AuthoredScenario(
                name = "withheld-tapped",
                description = "A tap opens a bank app's page, which is withheld from the model.",
                info = INFO,
                stimuli = listOf(AuthoredScenarios.followup("打开张三的聊天")),
                replies = { model ->
                    model
                        .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                        .calls(call("c2", "phone_tap", """{"screen":"s2","ref":"e2","reason":"打开张三的聊天"}"""))
                        .answers("点开以后是一个不能看的页面。")
                },
                screens = { ScriptedScreen(CHATS, BANK) },
            )
    }
}
