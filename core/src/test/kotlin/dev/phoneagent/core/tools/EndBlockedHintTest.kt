package dev.phoneagent.core.tools

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.AskResult
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.ports.ScreenDiff
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeInteraction
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.testing.text
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * `end_not_done` takes a required `summary`. A result that tells the model to end blocked and spells
 * out only `cause` reads like a complete call: the model makes it as written, gets it back as
 * invalid and spends a step. Each result that says so is pinned here as the text the model gets.
 */
class EndBlockedHintTest {
    private val tools = PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON)).associateBy { it.def.name }

    private suspend fun run(
        tool: String,
        args: String,
        ctx: FakeContext,
    ): ToolResult = tools.getValue(tool).execute(call(tool, args), ctx)

    private suspend fun ask(outcome: AskResult) =
        run("ask_user", """{"question":"选哪个？"}""", FakeContext(interaction = FakeInteraction(outcome))).text()

    private suspend fun handOff(outcome: HandoffResult) =
        run(
            "hand_to_user",
            """{"kind":"login"}""",
            FakeContext(interaction = FakeInteraction(handoffResult = outcome)),
        ).text()

    @Test
    fun `every result that says to end blocked names both arguments`() =
        runTest {
            val rateLimited =
                FakeScreen().apply {
                    onAct = { _, _ ->
                        ActionOutcome(
                            ActionOutcome.Status.Ok,
                            ActionOutcome.Effect.RATE_LIMITED,
                            Screens.CHAT.copy(id = SnapshotId("s13")),
                            ScreenDiff(base = SnapshotId("s12")),
                        )
                    }
                }
            val texts =
                linkedMapOf(
                    "ask_user expired" to ask(AskResult.Expired),
                    "ask_user unavailable" to ask(AskResult.Unavailable),
                    "hand_to_user declined" to handOff(HandoffResult.DECLINED),
                    "hand_to_user unavailable" to handOff(HandoffResult.UNAVAILABLE),
                    "hand_to_user failed" to handOff(HandoffResult.FAILED),
                    "phone_apps without a catalog" to run("phone_apps", "{}", FakeContext()).text(),
                    "no screen" to run("phone_key", """{"key":"back"}""", FakeContext(screen = null)).text(),
                    "rate limited" to
                        run("phone_key", """{"key":"back"}""", FakeContext(rateLimited)).text().lines().first(),
                )
            assertAll(EXPECTED.map { (name, expected) -> { assertEquals(expected, texts[name], name) } })
            assertEquals(EXPECTED.keys, texts.keys)
        }

    private companion object {
        const val HINT = "end_not_done（cause 用 blocked，summary 说明卡在哪、用户可以怎么办）"
        val EXPECTED =
            mapOf(
                "ask_user expired" to "用户一直没有回答（已超时）。不要替用户猜答案：按已经知道的继续，或者 $HINT。",
                "ask_user unavailable" to "现在没有人能回答（无人值守的任务）。按最稳妥的方式继续，做不了就 $HINT。",
                "hand_to_user declined" to "用户没有处理就把任务交回来了。不要绕过这一步：问用户怎么办（ask_user），或者 $HINT。",
                "hand_to_user unavailable" to "现在没有人能接手（无人值守的任务）。这一步只能用户来做：$HINT。",
                "hand_to_user failed" to
                    "切换屏幕失败：没能把 App 交到用户手上，用户没有接手。先用 phone_observe 重读一次。" +
                    "若已等过且这次仍没有可读窗口，调用 $HINT。",
                "phone_apps without a catalog" to
                    "这台手机上拿不到 App 列表。可以直接用包名打开（phone_launch app=com.example.app），否则 $HINT。",
                "no screen" to "现在没有可操作的屏幕（后台屏还没准备好），这一步没有执行。稍后再试；一直这样就 $HINT。",
                "rate limited" to "已按返回键，但 App 提示操作太频繁。先停一停，不要重复同样的动作；还不行就 $HINT。",
            )
    }
}
