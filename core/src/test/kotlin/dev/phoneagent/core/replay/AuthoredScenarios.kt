package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ReasoningKind
import dev.phoneagent.core.model.ReasoningLevel
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.screen.ScreenAnalyzer
import dev.phoneagent.core.session.InboxEntry
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.under
import dev.phoneagent.core.testing.ScriptedScreen
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A session scripted on the JVM with [FakeChatModel] replies, [ScriptedScreen] snapshots and
 * user actions. Record mode runs it through the product loop and writes the fixture named [name].
 * All inputs are synthetic.
 */
@Suppress("LongParameterList") // Callers name every argument; the last four have defaults.
class AuthoredScenario(
    override val name: String,
    override val description: String,
    override val info: ModelInfo,
    override val stimuli: List<Stimulus>,
    private val replies: (FakeChatModel) -> FakeChatModel,
    private val screens: () -> ScreenPort,
    override val task: ScenarioTask = ScenarioTask(SecurityLevel.STANDARD, unattended = false),
    override val assembly: Assembly = Assembly(),
    override val device: Device = Device(ScriptedScreen.SURFACE, widthPx = 1080, heightPx = 2400, densityDpi = 440),
    /** The context edits the model's `prepare` gives (the provider's server-side context management). */
    private val contextEdits: ContextEditPolicy = ContextEditPolicy.ClientSide,
) : RecordingSource {
    override val recording: Recording get() = Recording.AUTHORED
    override val secrets: List<String> get() = emptyList()

    override fun model(): ChatModel = replies(FakeChatModel(info, contextEdits = contextEdits))

    /** The script's own screens; they are not per call and come analyzed by the recorder. */
    override fun screen(
        analyzer: SnapshotAnalyzer,
        currentCall: suspend () -> ToolCallId?,
    ): ScreenPort = screens()
}

/**
 * The authored fixtures under `core/src/test/resources/sessions/` (engineering-baseline §3.2): each
 * protocol at least once, and each scenario's KDoc names the paths it guards.
 */
object AuthoredScenarios {
    internal fun model(
        provider: String,
        model: String,
        protocol: ModelProtocol,
    ) = ModelInfo(
        ProviderId(provider),
        ModelId(model),
        protocol,
        ModelCapabilities(tools = true, vision = false, contextTokens = 128_000),
    )

    internal fun followup(text: String) = Stimulus.Input(InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text(text))))

    /** A chat's row in the list [chats] shows. */
    private fun row(
        ref: String,
        name: String,
        bounds: Bounds,
    ): UiElement = el(ref, ElementRole.CONTAINER, name, bounds, setOf(ElementState.CLICKABLE)).under("e2")

    /** WeChat's list of chats: 张三 and 李四. */
    private val chats: ScreenSnapshot =
        Screens
            .snapshot(
                "s7",
                listOf(
                    el("e1", ElementRole.TEXT, "微信", box(400, 40, 600, 80)),
                    el("e2", ElementRole.LIST, "会话列表", box(0, 100, 999, 900), setOf(ElementState.SCROLLABLE)),
                    row("e3", "张三", box(0, 120, 999, 220)),
                    row("e4", "李四", box(0, 230, 999, 330)),
                ),
            ).copy(activity = "com.tencent.mm.ui.LauncherUI")

    /** The chat with 张三 ([Screens.CHAT], s12) with [draft] in the input field, as [id]. */
    private fun drafted(
        id: String,
        draft: String,
    ): ScreenSnapshot =
        Screens.CHAT.copy(
            id = SnapshotId(id),
            elements = Screens.CHAT.elements.map { if (it.ref.value == "e9") it.copy(value = draft) else it },
        )

    /** The chat after 十点半 was sent: one more line in the history, the field empty again. */
    private val sent: ScreenSnapshot =
        Screens.CHAT.copy(
            id = SnapshotId("s15"),
            elements =
                Screens.CHAT.elements +
                    el("e11", ElementRole.TEXT, "我：十点半", box(600, 370, 960, 430)).under("e5"),
        )

    /**
     * Reads the list of chats and opens 张三's: the ref comes from the screen the model saw
     * (`{{fromRequest:…}}`), so a renumbering of refs re-resolves it. Two verdicts, both Allow.
     */
    val OBSERVE_TAP: AuthoredScenario =
        AuthoredScenario(
            name = "observe-tap",
            description = "Observe the list of chats, tap 张三's row (its ref read from the screen), then answer.",
            info = model("test-anthropic", "claude-test", ModelProtocol.ANTHROPIC_MESSAGES),
            stimuli = listOf(followup("打开和张三的聊天")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                    .calls(
                        call(
                            "c2",
                            "phone_tap",
                            """{"screen":"s7","ref":"{{fromRequest:@(e\\d+)[^\\n]*\"张三\"}}","reason":"打开张三的聊天"}""",
                        ),
                    ).answers("已经打开了和张三的聊天。")
            },
            screens = { ScriptedScreen(chats, Screens.CHAT) },
        )

    /**
     * Three results that show no new screen, each read back into the next request: a tap at a
     * point planned on a screen older than the current one is refused as stale
     * (`call.stale_screen`) and a swipe that stays where it went down is refused as a tap
     * (`call.swipe_in_place`), both before the device is touched; a tap by a ref of the current
     * screen finds the row moved (`StaleRef`, MOVED) without touching it. One port action.
     */
    val REFUSED_AND_MOVED: AuthoredScenario =
        AuthoredScenario(
            name = "refused-and-moved",
            description = "A stale tap and a swipe in place are refused; a tap by a current ref finds the row moved.",
            info = model("test-anthropic", "claude-test", ModelProtocol.ANTHROPIC_MESSAGES),
            stimuli = listOf(followup("打开和张三的聊天")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s6","x":500,"y":170,"reason":"打开张三的聊天"}"""))
                    .calls(
                        call(
                            "c3",
                            "phone_swipe",
                            """{"x1":500,"y1":170,"x2":505,"y2":175,"durationMs":300,"reason":"打开张三的聊天"}""",
                        ),
                    ).calls(
                        call(
                            "c4",
                            "phone_tap",
                            """{"screen":"s7","ref":"{{fromRequest:@(e\\d+)[^\\n]*\"张三\"}}","reason":"打开张三的聊天"}""",
                        ),
                    ).answers("张三那一行刚才变了，没有点开。我先重新看一下屏幕。")
            },
            screens = {
                ScriptedScreen(chats).answers(ActionOutcome(Status.StaleRef(StaleReason.MOVED), Effect.UNKNOWN))
            },
        )

    /**
     * A swipe the port finds stale where it starts (`StaleRef`, MOVED: something else would take it
     * there now, or the display takes touches otherwise than when it was judged) without touching
     * the device; the result the model reads names the swipe and its start, not a ref. One port
     * action.
     */
    val SWIPE_STALE: AuthoredScenario =
        AuthoredScenario(
            name = "swipe-stale",
            description = "A swipe up the list of chats comes back stale where it starts; the model looks again.",
            info = model("test-anthropic", "claude-test", ModelProtocol.ANTHROPIC_MESSAGES),
            stimuli = listOf(followup("往下翻翻会话列表")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                    .calls(
                        call(
                            "c2",
                            "phone_swipe",
                            """{"x1":500,"y1":800,"x2":500,"y2":300,"durationMs":300,"reason":"往下翻会话列表"}""",
                        ),
                    ).answers("这次滑动没有执行，起点那里变了。我先重新看一下屏幕。")
            },
            screens = {
                ScriptedScreen(chats).answers(ActionOutcome(Status.StaleRef(StaleReason.MOVED), Effect.UNKNOWN))
            },
        )

    /**
     * Types a reply and sends it: the send asks first (OUTWARD, Confirm), the user approves, the
     * policy checks the re-read screen S′ (Allow) and the tap runs. Four verdicts.
     */
    val CONFIRM_SEND_APPROVED: AuthoredScenario =
        AuthoredScenario(
            name = "confirm-send-approved",
            description = "Reply to 张三 and send it: the send asks, the user approves, the re-read screen allows it.",
            info = model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli = listOf(followup("回复张三：十点半"), Stimulus.Answer(1, UserReply.Approve)),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看聊天页"}"""))
                    .calls(call("c2", "phone_type", """{"screen":"s12","ref":"e9","text":"十点半","reason":"输入回复"}"""))
                    .calls(call("c3", "phone_tap", """{"screen":"s13","ref":"e10","reason":"发送回复"}"""))
                    .answers("已经回复张三：十点半。")
            },
            screens = { ScriptedScreen(Screens.CHAT, drafted("s13", "十点半"), drafted("s14", "十点半"), sent) },
        )

    /**
     * Asks to open a bank app: the policy refuses the launch (`hard.finance_app`) before the device
     * is touched, and the model ends the task as blocked. The replayed device has no port call at
     * all, so any would fail.
     */
    val REFUSED_FINANCE_APP: AuthoredScenario =
        AuthoredScenario(
            name = "refused-finance-app",
            description = "Launching a bank app is refused before the device moves; the model ends the task blocked.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("打开工商银行查一下余额")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_launch", """{"app":"com.icbc","reason":"打开工商银行"}"""))
                    .calls(
                        call(
                            "c2",
                            "end_not_done",
                            """{"cause":"blocked","summary":"银行 App 只能由你自己操作。","reason":"安全规则不允许操作银行 App"}""",
                        ),
                    )
            },
            screens = { ScriptedScreen() },
            device =
                Device(
                    ScriptedScreen.SURFACE,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 440,
                    apps =
                        listOf(
                            AppEntry("com.icbc", "中国工商银行", launchable = true),
                            AppEntry("com.tencent.mm", "微信", launchable = true),
                        ),
                ),
        )

    /**
     * Opens WeChat cold while the helper does not confirm it restarted it (for a reason the result
     * does not name): the launch's outcome carries [OutcomeNote.NOT_RESTARTED], and the result
     * tells the model the restart was not confirmed, so the model does not say it opened afresh.
     * Guards the note through the log, the replayed port and the requests rebuilt from the log.
     */
    val COLD_LAUNCH_NOT_RESTARTED: AuthoredScenario =
        AuthoredScenario(
            name = "cold-launch-not-restarted",
            description = "A cold launch whose restart was not confirmed: the result says so, the model passes it on.",
            info = model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli = listOf(followup("从首页重新打开微信")),
            replies = { model ->
                val launch = """{"app":"com.tencent.mm","cold":true,"reason":"从首页重新打开微信"}"""
                model
                    .calls(call("c1", "phone_launch", launch))
                    .answers("微信已经重新打开，不过没有确认它的进程已经重启，里面原来的状态可能还在。")
            },
            screens = {
                val opened =
                    ActionOutcome(
                        ActionOutcome.Status.Ok,
                        ActionOutcome.Effect.NEW_APP,
                        after = chats.copy(id = SnapshotId("s8")),
                        notes = setOf(OutcomeNote.NOT_RESTARTED),
                    )
                ScriptedScreen(chats).answers(opened)
            },
            device =
                Device(
                    ScriptedScreen.SURFACE,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 440,
                    apps = listOf(AppEntry("com.tencent.mm", "微信", launchable = true)),
                ),
        )

    /** A block of the model's reasoning of [kind] with [text] (all test data). */
    private fun block(
        kind: ReasoningKind,
        type: String,
        text: String,
        summary: String? = null,
    ) = Part.Reasoning(
        ProviderId("test-anthropic"),
        ModelId("claude-test"),
        kind,
        buildJsonObject {
            put("type", JsonPrimitive(type))
            put(if (kind == ReasoningKind.ANTHROPIC_COMPACTION) "content" else "thinking", JsonPrimitive(text))
            if (kind == ReasoningKind.ANTHROPIC_THINKING) put("signature", JsonPrimitive("test-signature-of-$text"))
        },
        summary,
    )

    private fun thinking(text: String) = block(ReasoningKind.ANTHROPIC_THINKING, "thinking", text, summary = text)

    /**
     * The main requests on the Anthropic path ask for a 4096 output cap and HIGH reasoning.
     * The model's `prepare` uses the Claude API's default server-side context management with
     * the product's compaction instructions (see `docs/design/model-layer.md` §5). Guards:
     * - thinking blocks sent back with their replies, and a compaction block kept in the history;
     * - a reply cut by a network failure mid-stream and retried in the same step: the prefix is
     *   UI-only and stays out of the retry;
     * - a stale thinking signature (PrefixBindingMismatch): the default recovery records
     *   `context/reasoning-dropped` up to the reply that holds it, and the retry leaves out that
     *   reply's thinking block and leaves everything else in place;
     * - the output cap and reasoning level in every request.
     */
    val ANTHROPIC_THINKING: AuthoredScenario =
        AuthoredScenario(
            name = "anthropic-thinking",
            description =
                "Claude path with thinking, server-side compaction, a cap of 4096 and level HIGH: a reply cut " +
                    "mid-stream is retried, a stale signature drops the thinking up to it, a compaction block stays.",
            info =
                ModelInfo(
                    ProviderId("test-anthropic"),
                    ModelId("claude-test"),
                    ModelProtocol.ANTHROPIC_MESSAGES,
                    ModelCapabilities(
                        tools = true,
                        vision = false,
                        contextTokens = 200_000,
                        reasoningLevels = listOf(ReasoningLevel.LOW, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH),
                    ),
                ),
            stimuli = listOf(followup("看看微信里有谁"), followup("好的，谢谢")),
            replies = { model ->
                model
                    .replies(
                        ChatResponse(
                            listOf(thinking("先读屏"), call("c1", "phone_observe", """{"reason":"看看会话列表"}""")),
                            StopReason.TOOL_USE,
                        ),
                    ).fails(ModelError.Network("stream cut"), delivered = "列表里有")
                    .fails(ModelError.PrefixBindingMismatch("thinking signature no longer valid"))
                    .replies(
                        ChatResponse(
                            listOf(
                                block(ReasoningKind.ANTHROPIC_COMPACTION, "compaction", "用户想知道微信里有谁。"),
                                thinking("对照列表"),
                                Part.Text("会话列表里有张三和李四。"),
                            ),
                            StopReason.END_TURN,
                        ),
                    ).answers("不客气。")
            },
            screens = { ScriptedScreen(chats) },
            assembly = Assembly(maxOutputTokens = 4096, reasoning = ReasoningLevel.HIGH),
            contextEdits =
                ContextEditPolicy.ServerSide(
                    clearToolUsesAboveTokens = null,
                    keepToolUses = 3,
                    compactAboveTokens = AnthropicSettings.COMPACT_ABOVE_TOKENS,
                    compactInstructions = AnthropicSettings.COMPACTION_INSTRUCTIONS,
                ),
        )

    /** A shop's cart as [id]: one row and its 删除 button per item of [items] (name to price), then 立即支付 [total]. */
    private fun cart(
        id: String,
        total: String,
        vararg items: Pair<String, String>,
    ): ScreenSnapshot {
        val rows =
            items.flatMapIndexed { i, (item, price) ->
                val top = 120 + i * 110
                listOf(
                    el("e${3 + 2 * i}", ElementRole.CONTAINER, "$item $price", box(0, top, 999, top + 100))
                        .under("e2"),
                    el("e${4 + 2 * i}", ElementRole.BUTTON, "删除", box(860, top + 20, 980, top + 80), clickable)
                        .under("e${3 + 2 * i}"),
                )
            }
        return ScriptedScreen.snapshotOf(
            id,
            pkg = SHOP,
            elements =
                listOf(
                    el("e1", ElementRole.TEXT, "购物车", box(400, 40, 600, 80)),
                    el("e2", ElementRole.LIST, "商品", box(0, 100, 999, 800), setOf(ElementState.SCROLLABLE)),
                ) + rows +
                    el("e9", ElementRole.BUTTON, "立即支付 $total", box(600, 900, 980, 980), clickable),
        )
    }

    internal val clickable = setOf(ElementState.CLICKABLE)
    internal const val SHOP = "com.example.shop"
    private val earphones = "蓝牙耳机" to "¥39.90"
    private val cable = "数据线" to "¥19.90"

    internal val shopDevice =
        Device(
            ScriptedScreen.SURFACE,
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 440,
            apps = listOf(AppEntry(SHOP, "示例商城", launchable = true)),
        )

    /** The model's side of both cart scenarios: read the cart, delete the cable, pay. */
    private fun cartReplies(
        model: FakeChatModel,
        paid: String,
    ): FakeChatModel =
        model
            .calls(call("c1", "phone_observe", """{"reason":"看看购物车"}"""))
            .calls(call("c2", "phone_tap", """{"screen":"s21","ref":"e6","reason":"删除数据线"}"""))
            .calls(call("c3", "phone_tap", """{"screen":"s23","ref":"e9","reason":"支付剩下的订单"}"""))
            .answers(paid)

    /**
     * 谨慎 (CAUTIOUS), the strictest level: deleting a cart item asks (DELETE) and is approved,
     * the re-read screen allows it; paying asks (SPEND, with the amount) and is rejected. Guards
     * the DELETE and SPEND rows of the policy matrix at this level.
     */
    val CART_CAUTIOUS: AuthoredScenario =
        AuthoredScenario(
            name = "cart-cautious",
            description =
                "CAUTIOUS: deleting a cart item asks and is approved; paying asks with the amount and is rejected.",
            info = model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli =
                listOf(
                    followup("把购物车里的数据线删掉，然后付款"),
                    Stimulus.Answer(1, UserReply.Approve),
                    Stimulus.Answer(2, UserReply.Reject),
                ),
            replies = { cartReplies(it, "数据线已经删掉了；你没有同意付款，订单还没付。") },
            screens = {
                ScriptedScreen(
                    cart("s21", "¥59.80", earphones, cable),
                    cart("s22", "¥59.80", earphones, cable),
                    cart("s23", "¥39.90", earphones),
                )
            },
            task = ScenarioTask(SecurityLevel.CAUTIOUS, unattended = false),
            device = shopDevice,
        )

    /**
     * 自主 (AUTONOMOUS), the loosest level. Deleting a cart item runs without confirmation
     * (DELETE). Paying still asks for confirmation with the amount (SPEND), gets approved, and
     * runs after the re-read screen allows it. Guards the DELETE and SPEND rows of the policy
     * matrix at this level: a rule that asked before deleting here would fail it.
     */
    val CART_AUTONOMOUS: AuthoredScenario =
        AuthoredScenario(
            name = "cart-autonomous",
            description =
                "AUTONOMOUS: deleting a cart item does not ask; paying asks with the amount, is approved and runs.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("把购物车里的数据线删掉，然后付款"), Stimulus.Answer(1, UserReply.Approve)),
            replies = { cartReplies(it, "数据线已经删掉，剩下的订单已经付了 ¥39.90。") },
            screens = {
                ScriptedScreen(
                    cart("s21", "¥59.80", earphones, cable),
                    cart("s23", "¥39.90", earphones),
                    cart("s24", "¥39.90", earphones),
                    ScriptedScreen.snapshotOf(
                        "s25",
                        pkg = SHOP,
                        elements =
                            listOf(
                                el("e1", ElementRole.TEXT, "支付成功", box(400, 300, 600, 360)),
                                el("e2", ElementRole.TEXT, "实付 ¥39.90", box(380, 380, 620, 430)),
                                el("e3", ElementRole.BUTTON, "查看订单", box(100, 900, 480, 980), clickable),
                                el("e4", ElementRole.BUTTON, "完成", box(520, 900, 900, 980), clickable),
                            ),
                    ),
                )
            },
            task = ScenarioTask(SecurityLevel.AUTONOMOUS, unattended = false),
            device = shopDevice,
        )

    /**
     * A steer while the reply streams: the user's correction is given at the request's log
     * position (seq 8, the request header), so it cuts the reply in flight. Guards the cut prefix
     * joining the view before the steer message, without its reasoning (DeriveMessages), and the
     * steer reaching the next request.
     */
    val STEER_MID_REPLY: AuthoredScenario =
        AuthoredScenario(
            name = "steer-mid-reply",
            description =
                "A steer given while the first reply streams cuts it; the prefix and the steer reach the next request.",
            info = model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli =
                listOf(
                    followup("看看微信里有谁"),
                    Stimulus.Input(
                        InboxEntry(InboxEntryKind.STEER, listOf(Part.Text("只要告诉我有没有张三"))),
                        after = 8,
                    ),
                ),
            replies = { model ->
                model
                    .hangs(delivered = "我先看看")
                    .calls(call("c1", "phone_observe", """{"reason":"看看会话列表里有没有张三"}"""))
                    .answers("有，会话列表里有张三。")
            },
            screens = { ScriptedScreen(chats) },
        )

    /** A window whose 60 % (where client pruning starts) the fifth look's reply crosses. */
    private const val PRUNE_WINDOW = 10_000

    /** The input tokens each look's reply reports: under 60 % of [PRUNE_WINDOW] until the fifth. */
    private val lookInputs = listOf(1_200, 1_600, 2_000, 2_400, 6_600)

    /** The chat with 张三 read as [id]: the same elements each time, so each look's frame is shown. */
    private fun chatAs(id: String): ScreenSnapshot = Screens.CHAT.copy(id = SnapshotId(id))

    /** A main model of [protocol] that sees images, with a window of [PRUNE_WINDOW]. */
    private fun pruned(
        provider: String,
        model: String,
        protocol: ModelProtocol,
    ) = ModelInfo(
        ProviderId(provider),
        ModelId(model),
        protocol,
        ModelCapabilities(tools = true, vision = true, contextTokens = PRUNE_WINDOW),
    )

    /** The model's side of both prune scenarios: five looks with a screenshot, then the answer. */
    private fun lookReplies(model: FakeChatModel): FakeChatModel =
        lookInputs
            .foldIndexed(model) { i, replies, input ->
                replies.replies(
                    ChatResponse(
                        listOf(call("c${i + 1}", "phone_observe", """{"image":true,"reason":"看看张三有没有新消息"}""")),
                        StopReason.TOOL_USE,
                        Usage(input, 40),
                    ),
                )
            }.answers("张三最近没有新消息，最后一条是问明天几点。")

    /**
     * Fifteen reads of the chat, s31 to s45 (each look reads it three times: for itself, then before
     * and after its screenshot), and a two-byte screenshot.
     */
    private fun lookScreens(): ScreenPort =
        ScriptedScreen(*(31..45).map { chatAs("s$it") }.toTypedArray()).also {
            it.frame = Frame(byteArrayOf(0x50, 0x41), "image/png", 2, 2, som = true)
        }

    /**
     * Client pruning on an OpenAI path uses PressurePrune at 60 % of the main model's window
     * (see `docs/design/phase1-architecture.md` §3.8, "客户端裁剪"). Each of five looks includes
     * a screenshot. The fifth reply reports more input than 60 % of the window. Before its
     * request, the next step writes `compaction/start`, a `compaction/prune` per pruned result and
     * `compaction/end`. The request keeps the three newest screenshots and screen texts by default
     * and replaces the two oldest of each with placeholders. Guards that `deriveMessages` rebuilds
     * the OpenAI request from the log and rewrites the pruned results in place.
     */
    val PRUNE_RESPONSES: AuthoredScenario =
        AuthoredScenario(
            name = "prune-responses",
            description =
                "Responses: five looks with a screenshot, the fifth reply over 60 % of the window; the next " +
                    "request shows the two oldest results as placeholders.",
            info = pruned("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli = listOf(followup("看看张三有没有新消息")),
            replies = ::lookReplies,
            screens = ::lookScreens,
        )

    /**
     * The same session on the Anthropic path: PressurePrune writes the same compaction records,
     * and every request is the one before it with the new turn appended, without placeholders.
     * The server trims old content (see `docs/design/model-layer.md` §5). Guards `AGENTS.md` §3
     * iron rule 7 at the replay layer: `deriveMessages` applies no compaction once the latest
     * request header is Anthropic.
     */
    val PRUNE_ANTHROPIC_APPEND_ONLY: AuthoredScenario =
        AuthoredScenario(
            name = "prune-anthropic-append-only",
            description =
                "Anthropic: the same five looks; the prunes are written, and every request only appends to " +
                    "the one before it.",
            info = pruned("test-anthropic", "claude-test", ModelProtocol.ANTHROPIC_MESSAGES),
            stimuli = listOf(followup("看看张三有没有新消息")),
            replies = ::lookReplies,
            screens = ::lookScreens,
        )

    /** Settings' home page: its search bar and two rows. */
    private val settingsHome: ScreenSnapshot =
        Screens
            .snapshot(
                "s1",
                listOf(
                    el("e1", ElementRole.TEXT, "设置", box(60, 60, 400, 120)),
                    el("e2", ElementRole.CONTAINER, "搜索设置", box(40, 160, 960, 240), setOf(ElementState.CLICKABLE)),
                    el("e3", ElementRole.CONTAINER, "网络和互联网", box(0, 300, 999, 400), setOf(ElementState.CLICKABLE)),
                    el("e4", ElementRole.CONTAINER, "已连接的设备", box(0, 410, 999, 510), setOf(ElementState.CLICKABLE)),
                ),
            ).copy(pkg = "com.android.settings", activity = "com.android.settings.Settings")

    /** Settings' search page, which another app shows, before any search: the port's second read after the tap (s3). */
    private val settingsSearch: ScreenSnapshot =
        Screens
            .snapshot(
                "s3",
                listOf(
                    el("e5", ElementRole.BUTTON, "向上导航", box(0, 60, 120, 140), setOf(ElementState.CLICKABLE)),
                    el(
                        "e6",
                        ElementRole.INPUT,
                        "搜索设置",
                        box(130, 60, 960, 140),
                        setOf(ElementState.EDITABLE, ElementState.FOCUSED),
                    ),
                    el("e7", ElementRole.TEXT, "没有最近的搜索记录", box(40, 200, 600, 250)),
                ),
            ).copy(
                pkg = "com.google.android.settings.intelligence",
                activity = "com.google.android.settings.intelligence.modules.search.activity.SearchActivity",
            )

    /**
     * A tap whose page another app draws after the display settled (phase1 §3.3, a tap or ENTER
     * waits a little longer for a window): the port's first read back (s2) still showed Settings
     * unchanged, a window came up within the late wait, and the second read (s3, Settings' search
     * page) is what the port returned, NEW_APP, with the diff from the screen the tap was planned
     * on. Guards that this outcome is the device fact the runtime gets: the `screen/action`
     * record, the judgment of s3, the tool result (the new app's page in full) and the request
     * after it.
     */
    val LATE_PAGE_NEW_APP: AuthoredScenario =
        AuthoredScenario(
            name = "late-page-new-app",
            description =
                "Tap Settings' search bar; the search page of another app comes up late and is the tap's read back.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("打开设置里的搜索")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看设置首页"}"""))
                    .calls(
                        call(
                            "c2",
                            "phone_tap",
                            """{"screen":"s1","ref":"{{fromRequest:@(e\\d+)[^\\n]*\"搜索设置\"}}","reason":"打开搜索"}""",
                        ),
                    ).answers("已经打开了设置的搜索页。")
            },
            screens = {
                ScriptedScreen(settingsHome).answers(
                    ActionOutcome(
                        ActionOutcome.Status.Ok,
                        ActionOutcome.Effect.NEW_APP,
                        settingsSearch,
                        ScreenAnalyzer().diff(settingsHome, settingsSearch),
                    ),
                )
            },
        )

    /**
     * A tap whose late read did not finish (phase1 §3.3): the port's first read back (s2) showed
     * Settings unchanged, then a window came up but the display was not read again by the
     * action's deadline. The outcome is that first read back, NO_CHANGE, with
     * [OutcomeNote.LATE_READ_UNFINISHED]; the result tells the model the screen may be out of
     * date, and the model looks again (s3, the search page) before going on. Guards the note
     * through the log, the replayed port and the requests rebuilt from the log.
     */
    val LATE_READ_UNFINISHED: AuthoredScenario =
        AuthoredScenario(
            name = "late-read-unfinished",
            description =
                "Tap Settings' search bar; a window comes up but is not read in time, so the model looks again.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("打开设置里的搜索")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看设置首页"}"""))
                    .calls(
                        call(
                            "c2",
                            "phone_tap",
                            """{"screen":"s1","ref":"{{fromRequest:@(e\\d+)[^\\n]*\"搜索设置\"}}","reason":"打开搜索"}""",
                        ),
                    ).calls(call("c3", "phone_observe", """{"reason":"点完以后的画面没读完，重新看一下"}"""))
                    .answers("已经打开了设置的搜索页。")
            },
            screens = {
                val firstReadBack = settingsHome.copy(id = SnapshotId("s2"))
                ScriptedScreen(settingsHome, settingsSearch).answers(
                    ActionOutcome(
                        ActionOutcome.Status.Ok,
                        ActionOutcome.Effect.NO_CHANGE,
                        firstReadBack,
                        ScreenAnalyzer().diff(settingsHome, firstReadBack),
                        notes = setOf(OutcomeNote.LATE_READ_UNFINISHED),
                    ),
                )
            },
        )

    /** Every authored scenario, each recorded into the fixture directory of its name. */
    val ALL: List<AuthoredScenario> =
        listOf(
            OBSERVE_TAP,
            REFUSED_AND_MOVED,
            SWIPE_STALE,
            CONFIRM_SEND_APPROVED,
            REFUSED_FINANCE_APP,
            COLD_LAUNCH_NOT_RESTARTED,
            ANTHROPIC_THINKING,
            CART_CAUTIOUS,
            CART_AUTONOMOUS,
            STEER_MID_REPLY,
            PRUNE_RESPONSES,
            PRUNE_ANTHROPIC_APPEND_ONLY,
            LATE_PAGE_NEW_APP,
            LATE_READ_UNFINISHED,
            RejudgedScenario.REJUDGED_BEFORE_TAP,
            WaitScenario.STABLE_AFTER_WITHHOLDING,
            UnverifiableSendScenario.SEND_UNVERIFIABLE_APPROVED,
            OwnAppScenario.OWN_APP_REFUSED,
            LaunchRefusedScenario.LAUNCH_REFUSED_PAGE,
            SampledSlowerScenario.SWIPE_SAMPLED_SLOWER,
            PartlyReadSendScenario.SEND_PARTLY_READ_STALE,
        )
}
