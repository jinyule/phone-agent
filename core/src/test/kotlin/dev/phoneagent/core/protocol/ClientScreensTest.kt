@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.screen.ScreenDiffer
import dev.phoneagent.core.session.ScreenFrame
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tools.PhaseOneTools
import dev.phoneagent.core.tools.Samples
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * What of the screen reaches the computer (D12, design §3.5), with the loop assembled as the app
 * assembles it (the WP05 rules, the phase-1 tools, the presenter built for the driver's vision):
 * exactly the model view, so a page that forbids capture and a withheld page send no screenshot,
 * and a withheld page shows nothing of itself (its marks, `MARK…`).
 */
class ClientScreensTest {
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val frame = Frame(byteArrayOf(7, 8, 9), "image/jpeg", 720, 1280, som = true)

    private val look =
        buildJsonObject {
            put("image", true)
            put("reason", "看一下")
        }

    /** A page of a bank app: everything on it is marked. */
    private val bank: ScreenSnapshot =
        Screens
            .snapshot(
                "s20",
                listOf(
                    el("e1", ElementRole.BUTTON, "返回", box(0, 30, 80, 90), setOf(ElementState.CLICKABLE)),
                    el("e2", ElementRole.TEXT, "MARK_ELEMENT 余额 12,345.67", box(40, 200, 700, 260)),
                ),
            ).copy(pkg = "com.icbc", activity = "com.icbc.MARK_ACTIVITY")

    /** A settings page; the developer options are withheld from the model, the rest is not. */
    private fun settings(
        id: String,
        developer: Boolean = false,
    ): ScreenSnapshot {
        val label = if (developer) "MARK_DEV USB 调试" else "显示"
        val activity = if (developer) "DevelopmentSettingsActivity" else "Settings"
        return Screens
            .snapshot(id, listOf(el("e1", ElementRole.TEXT, label, box(40, 200, 700, 260))))
            .copy(pkg = "com.android.settings", activity = "com.android.settings.$activity")
    }

    private fun TestScope.rig(
        screen: ScriptedScreen,
        vision: Boolean = true,
    ) = ClientRig(
        this,
        policy = rules.engine,
        intents = rules.resolver,
        screen = screen,
        config = ClientConfig(vision = vision),
        toolsFor = { seeing ->
            PhaseOneTools.create(ScreenComponents(lexicon = rules.lexicon, vision = seeing).presenter)
        },
    )

    private fun screenOf(vararg pages: ScreenSnapshot) =
        ScriptedScreen(*pages).apply { frame = this@ClientScreensTest.frame }

    /** An observe with a screenshot asked for, the screen reading [pages] in turn. */
    private suspend fun TestScope.observed(
        vararg pages: ScreenSnapshot,
        vision: Boolean = true,
    ): Pair<CallToolResult, ScriptedScreen> {
        val screen = screenOf(*pages)
        val rig = rig(screen, vision)
        val answer = async { rig.tasks.submit(call("phone_observe", arguments = look)).answer() }
        runCurrent()
        return ((answer.await() as ClientAnswer.Result).result) to screen
    }

    /** The answer to an observe of a readable page whose blobs were [damage]d after it ran. */
    private suspend fun TestScope.damaged(damage: (MutableMap<String, ByteArray>, String) -> Unit): ClientAnswer {
        val rig = rig(screenOf(Screens.CHAT))
        val handle = rig.tasks.submit(call("phone_observe", arguments = look))
        runCurrent()
        val blobs =
            rig.storage.files.keys
                .filter { it.startsWith("sessions/pc1/blobs/") }
        assertTrue(blobs.isNotEmpty())
        for (blob in blobs) damage(rig.storage.files, blob)
        return handle.answer()
    }

    /** The answer of [rig] to [call], which must be a result. */
    private suspend fun TestScope.answer(
        rig: ClientRig,
        call: McpOutcome.Call,
    ): CallToolResult {
        val answer = async { rig.tasks.submit(call).answer() }
        runCurrent()
        return (answer.await() as ClientAnswer.Result).result
    }

    /** A tap of `e1` on [screen] as request [id]. */
    private fun tap(
        screen: String,
        id: Long,
    ) = call(
        "phone_tap",
        id,
        buildJsonObject {
            put("screen", screen)
            put("ref", "e1")
            put("reason", "返回")
        },
    )

    /** Where [this] says its screen is. */
    private val CallToolResult.screen get() = meta[CallToolResult.SCREEN]

    /** The text of [this] at [index]. */
    private fun CallToolResult.textAt(index: Int): String = (content[index] as ContentBlock.Text).text

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun CallToolResult.images(): List<ContentBlock.Image> = content.filterIsInstance<ContentBlock.Image>()

    private fun CallToolResult.text(): String =
        content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }

    @Test
    fun `with vision a readable page sends its screenshot, as the model would see it`() =
        runTest {
            val (result, screen) = observed(Screens.CHAT)
            val image = result.images().single()
            assertEquals(Base64.getEncoder().encodeToString(frame.bytes), image.data)
            assertEquals("image/jpeg", image.mimeType)
            assertEquals(1, screen.frameRequests.size)
        }

    @Test
    fun `a page that forbids capture sends no screenshot, and says so`() =
        runTest {
            val (result, screen) = observed(Screens.CHAT.copy(flags = setOf(ScreenFlag.SECURE)))
            assertEquals(emptyList<ContentBlock.Image>(), result.images())
            assertTrue(result.text().contains("这一页禁止截屏，没有附截图"), result.text())
            assertTrue(screen.frameRequests.isEmpty(), "never captured")
        }

    @Test
    fun `a page that forbids capture still sends its text, with vision or without (D12)`() =
        runTest {
            for (vision in listOf(true, false)) {
                val (result, screen) = observed(Screens.CHAT.copy(flags = setOf(ScreenFlag.SECURE)), vision = vision)
                assertEquals(emptyList<ContentBlock.Image>(), result.images(), "vision $vision")
                assertTrue("张三：明天几点到？" in result.text() && "发送" in result.text(), result.text())
                assertTrue(screen.frameRequests.isEmpty(), "vision $vision: never captured")
            }
        }

    @Test
    fun `a withheld page sends no screenshot and nothing of itself`() =
        runTest {
            val (result, screen) = observed(bank)
            assertEquals(emptyList<ContentBlock.Image>(), result.images())
            assertFalse("MARK" in result.toJson().toString(), result.toJson().toString())
            assertTrue(
                result.text().contains(
                    dev.phoneagent.core.agent
                        .LoopTexts()
                        .screenWithheld,
                ),
                result.text(),
            )
            assertTrue(screen.frameRequests.isEmpty(), "never captured")
        }

    @Test
    fun `a page that turns withheld between the look and the capture is never captured`() =
        runTest {
            val (result, screen) = observed(Screens.CHAT, bank)
            assertEquals(emptyList<ContentBlock.Image>(), result.images())
            assertFalse("MARK" in result.toJson().toString(), result.toJson().toString())
            assertTrue(screen.frameRequests.isEmpty(), "never captured")
        }

    @Test
    fun `a page that turns withheld after the capture sends no screenshot and keeps none, though captured`() =
        runTest {
            val screen = screenOf(settings("s1"), settings("s2"), settings("s3", developer = true))
            val rig = rig(screen)
            val answer = async { rig.tasks.submit(call("phone_observe", arguments = look)).answer() }
            runCurrent()
            val result = (answer.await() as ClientAnswer.Result).result
            assertEquals(1, screen.frameRequests.size, "captured while the page was readable")
            assertEquals(emptyList<ContentBlock.Image>(), result.images(), "the read after it withheld: dropped")
            assertEquals(emptyList<ScreenFrame>(), rig.events().filterIsInstance<ScreenFrame>(), "nor in the log")
            assertTrue(
                rig.storage.files.keys
                    .none { it.startsWith("sessions/pc1/blobs/") },
                "nor stored",
            )
            assertFalse("MARK" in result.toJson().toString(), result.toJson().toString())
            assertTrue(
                result.text().contains(
                    dev.phoneagent.core.agent
                        .LoopTexts()
                        .screenWithheld,
                ),
                result.text(),
            )
        }

    @Test
    fun `a card number on a readable page reaches the computer masked`() =
        runTest {
            val card = "6222021234567894"
            val page =
                Screens.CHAT.copy(
                    elements = Screens.CHAT_ELEMENTS + el("e30", ElementRole.TEXT, "卡号 $card", box(40, 400, 700, 460)),
                )
            val (result, _) = observed(page, vision = false)
            val json = result.toJson().toString()
            assertFalse(card in json || "62220212" in json, json)
            assertTrue("卡号 「疑似银行卡 尾号7894」" in result.text(), result.text())
        }

    @Test
    fun `a screenshot whose blob is gone or no longer matches gives no result at all`() =
        runTest {
            val internal = ClientAnswer.Failed(JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))
            assertEquals(internal, damaged { files, blob -> files.remove(blob) })
            assertEquals(internal, damaged { files, blob -> files[blob] = byteArrayOf(1, 2) })
        }

    @Test
    fun `without vision no page sends a screenshot`() =
        runTest {
            val (result, screen) = observed(Screens.CHAT, vision = false)
            assertEquals(emptyList<ContentBlock.Image>(), result.images())
            assertTrue(screen.frameRequests.isEmpty())
        }

    @Test
    fun `an observe names its page and the text that shows it`() =
        runTest {
            val rig = rig(screenOf(Screens.CHAT))
            val result = answer(rig, call("phone_observe", arguments = look))
            assertEquals(json("""{"snapshot":"s12","part":0,"form":"page"}"""), result.screen)
            assertTrue(result.textAt(0).startsWith("screen s12 · "), result.textAt(0))
        }

    @Test
    fun `an action names the diff after it and the text that shows it`() =
        runTest {
            val sent = Samples.chatWith("s13", sent = "我：十点半")
            val screen = screenOf(Screens.CHAT)
            val rig = rig(screen)
            answer(rig, call("phone_observe", arguments = look))
            screen.answers(ActionOutcome(Status.Ok, Effect.CHANGED, sent, ScreenDiffer().diff(Screens.CHAT, sent)))
            val result = answer(rig, tap("s12", 2))
            assertEquals(json("""{"snapshot":"s13","part":1,"form":"diff"}"""), result.screen)
            assertEquals("已点击 @e1。", result.textAt(0))
            assertTrue(result.textAt(1).startsWith("screen s13 · ") && "我：十点半" in result.textAt(1), result.textAt(1))
        }

    @Test
    fun `an action whose page could not be read names its note, and no snapshot`() =
        runTest {
            val screen = screenOf(Screens.CHAT)
            val rig = rig(screen)
            answer(rig, call("phone_observe", arguments = look))
            screen.answers(ActionOutcome(Status.Ok, Effect.CHANGED))
            val result = answer(rig, tap("s12", 2))
            assertEquals(json("""{"part":1,"form":"note"}"""), result.screen)
            assertTrue(result.textAt(1).contains("phone_observe"), result.textAt(1))
        }

    @Test
    fun `a withheld page is named like any other, and still shows nothing of itself`() =
        runTest {
            val (result, _) = observed(bank)
            assertEquals(json("""{"snapshot":"s20","part":0,"form":"page"}"""), result.screen)
            assertFalse("MARK" in result.toJson().toString(), result.toJson().toString())
        }

    @Test
    fun `a result that shows no screen names none`() =
        runTest {
            val rig = rig(screenOf(Screens.CHAT))
            answer(rig, call("phone_observe", arguments = look))
            val result = answer(rig, tap("s99", 2))
            assertTrue(result.isError)
            assertNull(result.screen)
        }
}
