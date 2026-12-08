package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.LogRecords.log
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The check an action of a call goes to the screen port with: the loop's (the runtime's judgment
 * at execution), never the tool's, and asked before any action the port returns as made
 * (`ScreenPort.act`, phase1 §3.8 "执行前重新裁定").
 */
class RecordingScreenCheckTest {
    private val c1 = ToolCallId("c1")
    private val call =
        ToolCall(c1, LoopHarness.TASK, LoopHarness.SESSION, "phone_tap", JsonObject(emptyMap()), reason = "看看")
    private val s1 = ScriptedScreen.snapshotOf("s1")
    private val s2 = ScriptedScreen.snapshotOf("s2")
    private val port = ScriptedScreen(s1, s2)
    private val events = mutableListOf<SessionEvent>(TaskStarted(SecurityLevel.STANDARD, unattended = false))
    private val recorded: List<SessionEvent> get() = events.drop(1)
    private val log =
        object : ScreenLog {
            override suspend fun record(event: SessionEvent) {
                events += event
            }

            override suspend fun records(): List<SessionRecord> = log(*events.toTypedArray())
        }

    private fun screen(
        port: ScreenPort = this.port,
        judged: SnapshotId? = null,
        rejudge: ActionCheck = ActionCheck.UNCHECKED,
    ) = RecordingScreen(
        port,
        call,
        judged,
        rejudge,
        SessionFiles(InMemoryStoragePort(), StoragePath("sessions/s1")).blobs,
        ScreenGate(IntentResolver { _, _, seen -> ActionIntent(IntentKind.READ, seen?.pkg) }, ScriptedPolicy()),
        "（不显示）",
        log,
    )

    @Test
    fun `an action goes to the port with the loop's check, not the tool's`() =
        runTest {
            val loopAsked = mutableListOf<ScreenSnapshot>()
            val toolAsked = mutableListOf<ScreenSnapshot>()
            val screen =
                screen(
                    judged = SnapshotId("s0"),
                    rejudge = { read ->
                        loopAsked += read
                        false
                    },
                )
            val back = UiAction.Key(SystemKey.BACK)

            val outcome =
                screen.act(back, on = SnapshotId("s1"), judged = SnapshotId("s9")) { read ->
                    toolAsked += read
                    true
                }

            val stale = ActionOutcome(Status.StaleRef(ActionOutcome.StaleReason.REJUDGED), Effect.UNKNOWN, s1)
            assertEquals(listOf(s1), loopAsked)
            assertEquals(emptyList<ScreenSnapshot>(), toolAsked)
            assertEquals(listOf<SnapshotId?>(SnapshotId("s0")), port.judged)
            assertEquals(Status.StaleRef(ActionOutcome.StaleReason.REJUDGED), outcome.status)
            assertEquals(ScreenActed(c1, SnapshotId("s1"), back, stale), recorded.first())
        }

    @Test
    fun `a port that asks without saying how it found the aim asks the loop's check as exact`() =
        runTest {
            val matches = mutableListOf<TouchMatch>()
            val loop =
                object : ActionCheck {
                    override suspend fun proceed(read: ScreenSnapshot): Boolean = error("asked with its match")

                    override suspend fun proceed(
                        read: ScreenSnapshot,
                        match: TouchMatch,
                    ): Boolean {
                        matches += match
                        return true
                    }
                }
            val made = ActionOutcome(Status.Ok, Effect.CHANGED, s2)
            val oneArgument =
                object : ScreenPort by port {
                    override suspend fun act(
                        action: UiAction,
                        on: SnapshotId?,
                        judged: SnapshotId?,
                        check: ActionCheck,
                    ): ActionOutcome = made.takeIf { check.proceed(s1) } ?: error("not let through")
                }

            val outcome =
                screen(
                    oneArgument,
                    rejudge = loop,
                ).act(UiAction.Key(SystemKey.BACK), on = null, judged = null)

            assertEquals(Status.Ok, outcome.status)
            assertEquals(listOf(TouchMatch.EXACT), matches)
        }

    @Test
    fun `an action the port made without asking its check is recorded, then fails the call`() =
        runTest {
            val made = ActionOutcome(Status.Ok, Effect.CHANGED, s2)
            val unasked =
                object : ScreenPort by port {
                    override suspend fun act(
                        action: UiAction,
                        on: SnapshotId?,
                        judged: SnapshotId?,
                        check: ActionCheck,
                    ): ActionOutcome = made
                }
            val back = UiAction.Key(SystemKey.BACK)

            val thrown = assertThrows<IllegalStateException> { screen(unasked).act(back, on = null, judged = null) }

            assertEquals("the screen port made an action without asking its check", thrown.message)
            assertEquals(listOf(ScreenActed(c1, null, back, made)), recorded)
        }

    @Test
    fun `an action the port did not make needs no check`() =
        runTest {
            val outcomes =
                listOf(
                    ActionOutcome(Status.StaleRef(ActionOutcome.StaleReason.MOVED), Effect.UNKNOWN, s2),
                    ActionOutcome(Status.Failed("no node"), Effect.UNKNOWN),
                )
            val back = UiAction.Key(SystemKey.BACK)
            for (made in outcomes) {
                val unasked =
                    object : ScreenPort by port {
                        override suspend fun act(
                            action: UiAction,
                            on: SnapshotId?,
                            judged: SnapshotId?,
                            check: ActionCheck,
                        ): ActionOutcome = made
                    }

                screen(unasked).act(back, on = null, judged = null)
            }
            assertEquals(outcomes.map { ScreenActed(c1, null, back, it) }, recorded.filterIsInstance<ScreenActed>())
        }
}
