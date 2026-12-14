package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.LogRecords.log
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.LaunchRefusal
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenJudged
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

/**
 * A launch refused for a known kind of reason ([Status.LaunchRefused]) reaches the tool as it is,
 * whatever was shown; the same status from an action breaks `ScreenPort.act` and reaches the tool
 * as a failure whose reason is withheld, while the log keeps what the port returned.
 */
class RecordingScreenLaunchRefusedTest {
    private val c1 = ToolCallId("c1")
    private val call =
        ToolCall(c1, LoopHarness.TASK, LoopHarness.SESSION, "phone_key", JsonObject(emptyMap()), reason = "看看")
    private val s1 = ScriptedScreen.snapshotOf("s1")
    private val s2 = ScriptedScreen.snapshotOf("s2")
    private val events = mutableListOf<SessionEvent>(TaskStarted(SecurityLevel.STANDARD, unattended = false))
    private val log =
        object : ScreenLog {
            override suspend fun record(event: SessionEvent) {
                events += event
            }

            override suspend fun records(): List<SessionRecord> = log(*events.toTypedArray())
        }
    private val refuse = Verdict.Refuse("hard.finance_app", "这个 App 不允许智能体操作。")

    private fun screen(
        port: ScreenPort,
        policy: PolicyEngine = ScriptedPolicy(),
    ) = RecordingScreen(
        port,
        call,
        null,
        ActionCheck.UNCHECKED,
        SessionFiles(InMemoryStoragePort(), StoragePath("sessions/s1")).blobs,
        ScreenGate(IntentResolver { _, _, seen -> ActionIntent(IntentKind.READ, seen?.pkg) }, policy),
        WITHHELD_TEXT,
        log,
    )

    @Test
    fun `an action answered with a refused launch is a failure whose reason is withheld, its read-back shown`() =
        runTest {
            val outcome = ActionOutcome(Status.LaunchRefused(LaunchRefusal.TASK_ELSEWHERE), Effect.CHANGED, s2)

            val acted =
                screen(ScriptedScreen(s1).answers(outcome))
                    .act(UiAction.Key(SystemKey.BACK), null, judged = null, check = ActionCheck.UNCHECKED)

            assertEquals(outcome.copy(status = Status.Failed(WITHHELD_TEXT)), acted)
            assertEquals(outcome, events.filterIsInstance<ScreenActed>().single().outcome)
            assertEquals(JudgmentOutcome.SHOWN, events.filterIsInstance<ScreenJudged>().single().outcome)
        }

    @Test
    fun `a launch refused for a known kind is given as it is, whatever was shown`() =
        runTest {
            val refused = Status.LaunchRefused(LaunchRefusal.NOT_EXPORTED)
            val wrong = mutableListOf<String>()
            for ((after, policy, shown) in listOf(
                Triple(null, ScriptedPolicy(), null),
                Triple(s2, ScriptedPolicy(refuse), s2.withheld()),
                Triple(s2, ScriptedPolicy(), s2),
            )) {
                val outcome = ActionOutcome(refused, Effect.UNKNOWN, after)
                val launched =
                    screen(
                        ScriptedScreen(s1).answers(outcome),
                        policy,
                    ).launch(LaunchTarget.Link("https://bank.example"))
                if (launched != ActionOutcome(refused, Effect.UNKNOWN, shown)) {
                    wrong += "read-back ${after?.id}: $launched"
                }
            }
            assertEquals(emptyList<String>(), wrong)
        }

    private companion object {
        const val WITHHELD_TEXT = "（不显示）"
    }
}
