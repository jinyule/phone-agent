package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.PolicyRejudged
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionLog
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
 * A live import of a log with a screen nobody judged (no `screen/judged`: S' of the re-check after
 * an approval, the read after a hand-off or a resume, the port's read an action was judged on
 * again, a read cut off before its judgment) is refused when the runtime's screen judgment would
 * withhold it: the phone logs that screen in full, as it does a withheld one. A screen it would show,
 * such as the chat S' of an approved send, is imported and listed for the privacy review. The
 * refusal names the seq of the record that keeps the screen, never its text.
 */
@Timeout(120)
class LiveLogGatedTest {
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

    private fun log(dir: Path): SessionLog =
        SessionCodec().read(dir.resolve(ReplayFiles.SESSION).readText().toByteArray())

    private fun fixture(name: String): Path = SnapshotMode.fixtures.resolve(name)

    /** Why [LiveLogSource.load] refused [dir], or `"loaded"` when it did not. */
    private fun refusal(dir: Path): String =
        try {
            LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the test checks.
            refused.message.orEmpty()
        }

    @Test
    fun `the re-check after an approval reading a bank app, logged in full and never judged, is not imported`() {
        val dir = pulled(RECHECK_ON_BANK)
        val records = log(dir).records
        val kept = records.filter { (it.event as? ScreenObserved)?.snapshot?.id == BANK.id }.map { it.seq }
        assertEquals(1, kept.size, "the re-check reads the bank app's page once")
        assertTrue(BANK.elements.any { it.name == MARKER } && MARKER in dir.resolve(ReplayFiles.SESSION).readText())
        assertTrue(BANK.id !in ScreenReads.judged(records), "nobody judged the re-check's read")
        val got = refusal(dir)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${kept.single()}: $REASON", got)
        assertFalse(MARKER in got)
    }

    @Test
    fun `the re-check after an approval reading the chat is imported, and listed as a screen nobody judged`() {
        val dir = pulledFixture(temp, fixture("confirm-send-approved"))
        val log = log(dir)
        val unjudged = ScreenReads.unjudged(log.records)
        assertTrue(unjudged.isNotEmpty(), "the approved send's re-check reads a screen nobody judged")
        assertEquals("loaded", refusal(dir))
        val checklist =
            PrivacyChecklist.text(
                NAME,
                log,
                ReplayFiles.load(fixture("confirm-send-approved")).scenario,
                ReplayOverride(),
                Gitleaks.Scan.Clean,
            )
        val section =
            checklist
                .lines()
                .dropWhile { it != "## ${PrivacyChecklist.UNJUDGED}" }
                .drop(1)
                .takeWhile { !it.startsWith("## ") }
        for (read in unjudged) {
            assertTrue(section.any { it.startsWith("- [ ] seq ${read.seq}: ") }, "seq ${read.seq} in:\n$checklist")
        }
    }

    /** The records of observe-tap with [events] appended. */
    private fun observeTapWith(vararg events: SessionEvent): List<SessionRecord> {
        val records = observeTap()
        return records + events.mapIndexed { i, event -> SessionRecord(records.size + 1L + i, 0, event) }
    }

    private fun observeTap(): List<SessionRecord> =
        SessionCodec()
            .read(
                Tokens.materializeSession(fixture("observe-tap").resolve(ReplayFiles.SESSION).readText()).toByteArray(),
            ).records

    @Test
    fun `a screen nobody judged is refused at its seq when the screen judgment withholds it, whoever read it`() {
        val first = observeTap().size + 1L
        val call = observeTap().firstNotNullOf { (it.event as? ToolCallRecorded)?.call?.id }
        val tap = UiAction.Tap(Target.Ref(ElementRef("e1")))
        val back = { screen: ScreenSnapshot ->
            ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.CHANGED, after = screen)
        }
        val refused = Verdict.Refuse("hard.finance_app", "not this app")
        val withheld =
            ScreenJudged(call, BANK.id, JudgmentPurpose.TOOL, JudgmentOutcome.WITHHELD, "hard.finance_app", hint = null)
        val cells =
            mapOf(
                "the log as it is" to (observeTapWith() to emptyList()),
                "a re-check's read of the bank app, under its call" to
                    (observeTapWith(ScreenObserved(call, BANK)) to listOf("seq $first: $REASON")),
                "the port's read of the bank app an action was judged on again" to (
                    observeTapWith(
                        PolicyRejudged(call, 1, BANK, TouchMatch.EXACT, ActionIntent(IntentKind.NAVIGATE), refused),
                    ) to
                        listOf("seq $first: $REASON")
                ),
                "an action's read-back of the bank app, cut off before its judgment" to
                    (observeTapWith(ScreenActed(call, null, tap, back(BANK))) to listOf("seq $first: $REASON")),
                "a launch's read-back of the bank app, cut off before its judgment" to (
                    observeTapWith(ScreenLaunched(call, LaunchTarget.App("com.icbc"), back(BANK))) to
                        listOf("seq $first: $REASON")
                ),
                "the read after a resume, of the bank app, for no call" to
                    (observeTapWith(ScreenObserved(null, BANK)) to listOf("seq $first: $REASON")),
                "two of them, each at its seq" to (
                    observeTapWith(ScreenObserved(call, BANK), ScreenObserved(call, BANK_AGAIN)) to
                        listOf("seq $first: $REASON", "seq ${first + 1}: $REASON")
                ),
                "a re-check's read of a chat" to (observeTapWith(ScreenObserved(call, CHATS)) to emptyList()),
                "the bank app judged withheld: refused as withheld, once" to (
                    observeTapWith(ScreenObserved(call, BANK), withheld) to
                        listOf("seq ${first + 1}: screen/judged WITHHELD: $WITHHELD")
                ),
            )
        val got = cells.mapValues { LiveLogSource.refusals(it.value.first) }
        assertEquals(cells.mapValues { it.value.second }, got)
        got.values.flatten().forEach { assertFalse(MARKER in it, it) }
    }

    @Test
    fun `a screen nobody judged is refused without its text when the assembly makes no policy`() {
        val records = observeTapWith(ScreenObserved(null, CHATS))
        val tuning = Assembly(tuning = mapOf("noSuchKnob" to 1))
        val owner = Assembly(ownPackages = setOf("not a package"))
        val got = listOf(tuning, owner).map { LiveLogSource.refusals(records, it) }
        assertEquals(List(2) { listOf(NO_GATE) }, got)
        assertEquals(
            emptyList<String>(),
            LiveLogSource.refusals(observeTap(), tuning),
            "no screen to judge, no policy needed",
        )
    }

    private companion object {
        const val NAME = "recheck-bank"
        val KEYS = listOf("not-a-real-key")

        /** The text of the bank app's screen, synthetic. */
        const val MARKER = "活期余额 12345.67（合成）"

        /** The fixed reason of the refusal of a screen nobody judged that the screen judgment withholds. */
        const val REASON =
            "a screen nobody judged that the screen judgment withholds: the log keeps it in full, and a live " +
                "fixture would keep it too"

        /** The fixed reason of a withheld screen's refusal. */
        const val WITHHELD =
            "the log keeps the full screen the model was not shown, and a live fixture would keep it too"

        /** The fixed reason when the assembly makes no policy to judge a screen nobody judged. */
        const val NO_GATE =
            "live.json: assembly makes no policy (own packages, own labels or tuning the rules refuse), so the " +
                "screens nobody judged cannot be judged"

        /** A bank app's account page: on the list of refused apps, withheld from the model. */
        val BANK: ScreenSnapshot =
            Screens
                .snapshot(
                    "s14",
                    listOf(
                        el("e1", ElementRole.TEXT, "我的账户", box(300, 40, 700, 80)),
                        el("e2", ElementRole.TEXT, MARKER, box(100, 200, 900, 260)),
                    ),
                ).copy(pkg = "com.icbc", activity = "com.icbc.activity.AccountActivity")

        /** The bank app's page read again, under another id. */
        val BANK_AGAIN: ScreenSnapshot = BANK.copy(id = SnapshotId("s15"))

        /** A list of chats in WeChat, which the screen judgment shows. */
        val CHATS: ScreenSnapshot =
            Screens.snapshot(
                "s16",
                listOf(el("e1", ElementRole.TEXT, "微信", box(400, 40, 600, 80)), el("e2", ElementRole.TEXT, "张三")),
            )

        /** confirm-send-approved, but the screen read again after the approval is the bank app's. */
        val RECHECK_ON_BANK: AuthoredScenario = recheckOn("recheck-bank", BANK)
    }
}

/** The chat with a draft in its input field. */
private fun drafted(
    id: String,
    draft: String,
): ScreenSnapshot =
    Screens.CHAT.copy(
        id = SnapshotId(id),
        elements = Screens.CHAT.elements.map { if (it.ref.value == "e9") it.copy(value = draft) else it },
    )

/**
 * confirm-send-approved as [name], recorded with [assembly], but the screen read again after the
 * approval is [screen]: the runtime reads it in full and judges none of it.
 */
fun recheckOn(
    name: String,
    screen: ScreenSnapshot,
    assembly: Assembly = Assembly(),
): AuthoredScenario =
    AuthoredScenario(
        name = name,
        description = "The send asks, the user approves, the screen read again is another one.",
        info = AuthoredScenarios.model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
        stimuli = listOf(AuthoredScenarios.followup("回复张三：十点半"), Stimulus.Answer(1, UserReply.Approve)),
        replies = { model ->
            model
                .calls(call("c1", "phone_observe", """{"reason":"看看聊天页"}"""))
                .calls(call("c2", "phone_type", """{"screen":"s12","ref":"e9","text":"十点半","reason":"输入回复"}"""))
                .calls(call("c3", "phone_tap", """{"screen":"s13","ref":"e10","reason":"发送回复"}"""))
                .answers("没有发出去。")
        },
        screens = { ScriptedScreen(Screens.CHAT, drafted("s13", "十点半"), screen) },
        assembly = assembly,
    )
