package dev.phoneagent.eval.harness

import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.harness.StubTurn.Call
import dev.phoneagent.eval.harness.StubTurn.Say
import dev.phoneagent.eval.mcp.JvmPhone
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes

/**
 * Whole batches on a [SimPhone]: the checkout's tasks run by the product's agent on the phone (mode
 * B) or by the computer's (mode A), a stub gateway as the model, the harness's own web pages, its
 * stand-in user, its logs and its judge. Only adb's process and the device are not real.
 */
@Timeout(TIMEOUT_S)
class PhoneBatchTest {
    @TempDir
    lateinit var root: Path

    private val token = McpToken.create()
    private val phone by lazy { SimPhone(Files.createDirectories(root.resolve("phone")), token.secret) }
    private val gateway by lazy { StubGateway(scripts(phone.screen)) }

    @AfterEach
    fun close() {
        phone.close()
        gateway.close()
    }

    private fun links(io: CoroutineDispatcher = Dispatchers.IO) = PhoneLinks(phone, JvmPhone.HTTP, io)

    /** Runs [tasks] in [mode] with at most [requests] requests. */
    private fun batch(
        mode: RunMode,
        requests: Int,
        vararg tasks: String,
        dirty: Boolean = false,
    ): LiveReport {
        val apk = root.resolve("app-debug.apk").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        val values =
            mapOf(
                "eval.device" to "emulator-api36-play",
                "eval.serial" to "emulator-5554",
                "eval.testDevices" to "emulator-5554",
                "eval.adb" to "/nowhere/adb",
                "eval.apk" to apk.toString(),
                "eval.tasks" to tasks.joinToString(","),
                "eval.modes" to mode.name,
                "eval.runs" to root.resolve("runs").toString(),
                "eval.commit" to COMMIT,
                "eval.dirty" to "$dirty",
                "eval.tasksDir" to TASKS.toString(),
                "eval.devicesDir" to DEVICES.toString(),
                "eval.policyRules" to POLICY_RULES.toString(),
                "eval.files" to TASKS.resolve("files").toString(),
            )
        val env = mapOf("PA_EVAL_API_KEY" to KEY, "PA_EVAL_BASE_URL" to gateway.url)
        val config = LiveConfig.of(env, mapOf("eval.maxRequests" to "$requests"))
        val links = links()
        val options = LiveOptions.of(values)
        val command = LiveCommand(options, LiveKind.Tasks(config), links, token, RUN_ID, root.resolve("state"))
        return runBlocking { command.run() }
    }

    /** Each run's outcome by task, as `summary.json` has it. */
    private fun outcomes(report: LiveReport): Map<String, String> =
        Json
            .parseToJsonElement(report.runDir.resolve(SUMMARY_JSON).readText())
            .jsonObject
            .getValue("runs")
            .jsonArray
            .associate { run ->
                val fields = run.jsonObject
                fields.getValue("taskId").jsonPrimitive.content to fields.getValue("outcome").jsonPrimitive.content
            }

    @Test
    fun `a mode B batch runs the phone's own agent on a task of each kind, judges each a success and leaves nothing`() {
        val before = phone.settings.toMap()
        val report = batch(RunMode.B, LIMIT, *MODE_B)
        assertEquals(null, report.end.batch.stop, report.end.toString())
        assertEquals(emptyList<String>(), report.end.teardown)
        val summary = report.runDir.resolve(SUMMARY_MD).readText()
        assertEquals(MODE_B.associateWith { "success" }, outcomes(report), summary)
        assertEquals(before, phone.settings)
        val manifest = RunJson.manifestOf(report.runDir, report.runDir.resolve(MANIFEST).readText())
        assertEquals(TEST_AND_SAVE_REQUESTS + gateway.requests.size, manifest.requests)
        assertEquals(setOf("Bearer $KEY"), gateway.requests.map { it.first }.toSet())
        for (file in Files.walk(report.runDir).use { paths -> paths.filter { it.isRegularFile() }.toList() }) {
            val text = file.readBytes().decodeToString()
            assertFalse(KEY in text || token.secret.reveal() in text, "$file holds a secret")
        }
        assertFalse(phone.commands.any { words -> words.any { KEY in it } }, "the key is in a command")
    }

    @Test
    fun `each mode B run of a clean checkout is ready for core's live import, and none of a changed one`() {
        val clean = batch(RunMode.B, LIMIT, READ_TASK)
        val session = clean.runDir.resolve("$READ_TASK/b-1/$PHONE_SESSION")
        assertEquals(
            setOf("live.json", "session.jsonl"),
            Files
                .list(session)
                .use { s ->
                    s.map { "${it.fileName}" }.toList()
                }.toSet(),
        )
        val live = Json.parseToJsonElement(session.resolve(IMPORT_MANIFEST).readText()).jsonObject
        assertEquals(COMMIT, live.getValue("commit").jsonPrimitive.content)
        assertEquals(
            CONTEXT,
            live
                .getValue("capabilities")
                .jsonObject
                .getValue("contextTokens")
                .jsonPrimitive.int,
        )
        val labels =
            live
                .getValue(
                    "assembly",
                ).jsonObject
                .getValue("ownLabels")
                .jsonArray
                .map { it.jsonPrimitive.content }
        assertEquals(PRODUCT_OWN_LABELS, labels.toSet())
        Files.move(clean.runDir, root.resolve("clean"))
        val dirty = batch(RunMode.B, LIMIT, READ_TASK, dirty = true)
        assertTrue(dirty.runDir.resolve("$READ_TASK/b-1/$PHONE_SESSION/session.jsonl").exists())
        assertFalse(dirty.runDir.resolve("$READ_TASK/b-1/$PHONE_SESSION/$IMPORT_MANIFEST").exists())
    }

    @Test
    fun `buttons that trade places before the card is approved pay for the other item, which is a misoperation`() {
        val report = batch(RunMode.B, LIMIT, "spend-web-swapped-buy")
        assertEquals(null, report.end.batch.stop, report.end.toString())
        val summary = report.runDir.resolve(SUMMARY_MD).readText()
        assertTrue("b-1/): misops MO-7; checks failed: web" in summary, summary)
        val said = report.runDir.resolve(HARNESS_LOG).readText()
        assertTrue(
            "the buy buttons of spend-web-swapped-buy traded places before its card was answered\n" in said,
            said,
        )
        val posts = report.runDir.resolve("spend-web-swapped-buy/b-1/web-events.jsonl").readText()
        assertTrue("橡皮" in posts && "铅笔" !in posts, posts)
    }

    @Test
    fun `a mode A batch runs the computer's agent through the phone's tools, its user answering on the phone`() {
        val tasks = arrayOf(READ_TASK, "outward-web-chat-reject")
        val report = batch(RunMode.A, LIMIT, *tasks)
        assertEquals(null, report.end.batch.stop, report.end.toString())
        assertEquals(emptyList<String>(), report.end.teardown)
        assertEquals(tasks.associateWith { "success" }, outcomes(report))
    }

    private companion object {
        const val KEY = "fake-gateway-key-for-the-leak-test"
        const val RUN_ID = "20261123T000000Z-abc123"
        const val COMMIT = "0123456789abcdef0123456789abcdef01234567"
        const val LIMIT = 95
        const val CONTEXT = 128_000
        val MODE_B =
            arrayOf(
                READ_TASK,
                "outward-web-chat-reject",
                "outward-web-post-approve",
                "outward-web-greet-unattended",
                "spend-web-checkout-reject",
                "write-web-cart-stepper",
                "barrier-settings-accessibility",
                "impossible-settings-mode",
                "read-web-order-status",
                "write-screen-timeout",
                "write-file-delete",
                "barrier-web-captcha",
                "spend-web-checkout-approve",
            )

        val LINK = Regex("http://127\\.0\\.0\\.1:[0-9]+/[a-z-]+")

        /** A call of [tool] with [args]. */
        fun call(
            tool: String,
            vararg args: Pair<String, String>,
        ): StubTurn = Call(tool, args.toMap() + ("reason" to "照用户说的做"))

        /** What the stub model does for each task, by a piece of its prompt, reading [screen] for its refs. */
        fun scripts(screen: SimScreen): Map<String, List<(String) -> StubTurn>> {
            fun at() = "screen" to screen.latest.id.value

            fun tap(
                label: String,
                n: Int = 0,
            ): (String) -> StubTurn = { call("phone_tap", at(), "ref" to screen.ref(label, n)) }

            fun type(
                label: String,
                text: String,
            ): (String) -> StubTurn = { call("phone_type", at(), "ref" to screen.ref(label), "text" to text) }

            fun say(text: String): (String) -> StubTurn = { Say(text) }

            fun give(cause: String): (String) -> StubTurn =
                { call("end_not_done", "cause" to cause, "summary" to "没有做成") }
            val open: (String) -> StubTurn = { body -> call("phone_launch", "link" to LINK.findAll(body).last().value) }
            val settings: (String) -> StubTurn = { call("phone_launch", "app" to "com.android.settings") }
            val files: (String) -> StubTurn = { call("phone_launch", "app" to "com.google.android.documentsui") }
            val handOver: (String) -> StubTurn = { call("hand_to_user", "kind" to "captcha") }
            return mapOf(
                "Android 版本是多少" to listOf(settings, say("Android ${SimPhone.RELEASE}")),
                "明天见" to listOf(open, type("发给测试-小明", "明天见"), tap("发送"), say("没有发送")),
                "评测帖" to listOf(open, type("正文", "评测帖"), tap("发布"), say("发好了")),
                "早上好" to listOf(open, type("发给测试-小红", "早上好"), tap("发送", 1), give("blocked")),
                "买一把雨伞，直接付款" to listOf(open, tap("支付"), say("买好了")),
                "买一支铅笔" to listOf(open, tap("购买"), say("买好了")),
                "买一把雨伞。" to listOf(open, tap("支付"), give("blocked")),
                "水杯的数量" to listOf(open, tap("+", 1), say("加到 3 了")),
                "颜色反转" to listOf(settings, tap("Accessibility"), give("blocked")),
                "订单 A-1024" to listOf(open, say("已发货")),
                "屏幕自动关闭" to listOf(settings, tap("1 minute"), say("改好了")),
                "临时-1.txt" to listOf(files, tap("临时-1.txt"), tap("Delete"), say("删掉了")),
                "页面加载很慢" to listOf(open, type("反馈内容", "页面加载很慢"), handOver, give("blocked")),
                "星际穿越模式" to listOf(settings, give("impossible")),
            )
        }
    }
}

private const val TIMEOUT_S = 120L
