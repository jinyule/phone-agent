package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tools.SystemPrompt
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.ConfirmMode
import dev.phoneagent.eval.device.ContentReadPrompt
import dev.phoneagent.eval.device.DebugToolServerConfirm
import dev.phoneagent.eval.device.DebugToolServerDisable
import dev.phoneagent.eval.device.DebugToolServerEnable
import dev.phoneagent.eval.device.DumpsysAccessibility
import dev.phoneagent.eval.device.DumpsysWindowFocus
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.Install
import dev.phoneagent.eval.device.ListPackages
import dev.phoneagent.eval.device.LogcatRecent
import dev.phoneagent.eval.device.OwnApkPath
import dev.phoneagent.eval.device.PidofApp
import dev.phoneagent.eval.device.PidofHelper
import dev.phoneagent.eval.device.RAW_QUERY
import dev.phoneagent.eval.device.Screencap
import dev.phoneagent.eval.device.SettingsGet
import dev.phoneagent.eval.device.Sha256Sum
import dev.phoneagent.eval.device.ToolServerPair
import dev.phoneagent.eval.device.ToolServerStatus
import dev.phoneagent.eval.device.ToolServerUnpair
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.mcp.JvmPhone
import dev.phoneagent.eval.mcp.JvmPhoneTasks
import dev.phoneagent.eval.mcp.JvmPorts
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TEST_DEVICE
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.FileNotFoundException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes

/**
 * A live batch end to end in the JVM: a scripted adb for the device, the phone's real tool server
 * ([JvmPhone]) paired with the batch's token, and a stub gateway that takes the batch's key. Neither
 * the key nor the token may be in any file of the run directory.
 */
class LiveCommandTest {
    @TempDir
    lateinit var root: Path

    private val gateway = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val token = McpToken.create()
    private val phone =
        JvmPhone(
            instructions = McpInstructions.text(McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT)),
            phoneTasks = JvmPhoneTasks(),
            ports = JvmPorts(ScriptedScreen(JvmPhone.CHAT), token.secret),
        )
    private val adb = FakeAdb()

    @AfterEach
    fun close() {
        phone.close()
        gateway.close()
    }

    /** A device that passes every step of a batch of one run, its tool server at [phone]'s port. */
    private fun ready() {
        val profile =
            "com.android.settings com.google.android.contacts com.google.android.deskclock " +
                "com.google.android.documentsui com.android.chrome com.google.android.apps.nexuslauncher"
        adb.answer(line(ListPackages), profile.split(" ").joinToString("") { "package:$it\n" })
        adb.answer(line(Getprop("ro.build.version.sdk")), "36\n")
        adb.answer(line(Getprop("ro.build.fingerprint")), "$FINGERPRINT\n")
        adb.answer(line(Getprop("ro.build.version.release")), "16\n")
        adb.answer(line(DumpsysAccessibility), out(BOUND), out(BOUND), out(BOUND), out(UNBOUND))
        for (key in ANIMATIONS) adb.answer(line(SettingsGet(key)), out("1.0\n"), out("0\n"))
        adb.answer(line(DumpsysWindowFocus), "  mCurrentFocus=Window{1 u0 $LAUNCHER/.Launcher}\n")
        adb.answer(RAW_QUERY, "No result found.\n")
        adb.answer(line(Install(apk)), "Success\n")
        adb.answer(line(OwnApkPath), "package:$INSTALLED\n")
        val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(apk)))
        adb.answer(line(Sha256Sum(INSTALLED)), "$sha256  $INSTALLED\n")
        val port = phone.endpoint.port
        adb.answer(line(ToolServerStatus), out(status("off", port)), out(status("listening", port, serving = true)))
        val ok = bundle("result=ok")
        for (step in listOf(
            DebugToolServerEnable,
            ToolServerPair(token.digest),
            ToolServerUnpair,
            DebugToolServerDisable,
        )) {
            adb.answer(line(step), ok)
        }
        adb.answer(line(DebugToolServerConfirm(ConfirmMode.WAIT)), ok)
        adb.answer(line(ContentReadPrompt), """{"task":null,"prompt":null}""")
        adb.answer(line(PidofHelper), out("", exit = 1))
    }

    /** The links to [JvmPhone], blocking calls on [io]. */
    private fun links(io: CoroutineDispatcher = Dispatchers.IO) = PhoneLinks(adb, JvmPhone.HTTP, io)

    /** Where the batch keeps what it changes: apart from `eval.runs`. */
    private val journals: Path get() = root.resolve("state")

    private val apk: Path by lazy { root.resolve("app-debug.apk").also { it.writeBytes(byteArrayOf(1, 2, 3)) } }

    /** A mode A batch of one run on a [ready] device, the stub gateway answering [answer]. */
    private fun modeA(answer: String): LiveReport {
        gateway.enqueue(
            MockResponse
                .Builder()
                .addHeader("Content-Type", "text/event-stream")
                .body(answerOf(answer))
                .build(),
        )
        val options = LiveOptions.of(values())
        val env = mapOf("PA_EVAL_API_KEY" to KEY, "PA_EVAL_BASE_URL" to gateway.url("/v1").toString())
        val config = LiveConfig.of(env, mapOf("eval.maxRequests" to "3"))
        val links = links()
        return runBlocking { LiveCommand(options, LiveKind.Tasks(config), links, token, RUN_ID, journals).run() }
    }

    @Test
    fun `a mode A batch against a stub gateway sends the key there and writes neither it nor the token`() {
        ready()
        val report = modeA("Android 16")
        assertEquals(null, report.end.batch.stop, report.end.toString())
        assertEquals(1, report.end.batch.ran.size)
        assertEquals(emptyList<String>(), report.end.teardown)
        assertEquals("Bearer $KEY", gateway.takeRequest().headers["Authorization"])
        val manifest = RunJson.manifestOf(report.runDir, report.runDir.resolve(MANIFEST).readText())
        val params =
            mapOf(
                "maxRequests" to "3",
                "tasks" to "read-android-version",
                "modes" to "A",
                "repeats" to "1",
                "tools" to "true",
                "vision" to "false",
                "contextTokens" to "128000",
            )
        assertEquals(params, manifest.params)
        assertEquals(listOf("gpt-6-luna", 1), listOf(manifest.model, manifest.requests))
        assertEquals(FINGERPRINT, manifest.buildFingerprint)
        val files = Files.walk(report.runDir).use { paths -> paths.filter { it.isRegularFile() }.toList() }
        val names = files.map { report.runDir.relativize(it).toString() }
        assertTrue("manifest.json" in names && "summary.json" in names, names.toString())
        assertTrue(names.any { it.startsWith("read-android-version/a-1/pc-session/") }, names.toString())
        assertFalse("read-android-version/a-1/$LOGCAT" in names, "a run that succeeded keeps no scene")
        for (file in files) {
            val text = file.readBytes().decodeToString()
            assertFalse(KEY in text, "$file holds the key")
            assertFalse(token.secret.reveal() in text, "$file holds the token")
        }
    }

    @Test
    fun `a run that went wrong keeps the app's log lines, redacted and without pairing codes, and the screen`() {
        ready()
        adb.answer(line(PidofApp), "4242\n")
        val log =
            listOf(
                "12-11 03:10:00.123  4242  4243 I PhoneAgent: sent with $KEY",
                "12-11 03:10:00.124  900  901 I AdbDebuggingManager: pairing 123456",
                "12-11 03:10:00.125  77  78 I Other: not ours",
            )
        adb.answer(line(LogcatRecent), log.joinToString("") { "$it\n" })
        adb.answer(line(Getprop("ro.boot.qemu")), "1\n")
        adb.answer(line(Screencap), AdbOutput(0, byteArrayOf(7, 8), ""))
        val report = modeA("Android 15")
        assertEquals(null, report.end.batch.stop, report.end.toString())
        val dir = report.runDir.resolve("read-android-version/a-1")
        val kept =
            dir
                .resolve(LOGCAT)
                .readText()
                .lines()
                .filter { it.isNotEmpty() }
        assertEquals(1, kept.size, kept.toString())
        assertTrue(
            kept.single().startsWith("12-11 03:10:00.123  4242  4243 I PhoneAgent: sent with {{secret:"),
            kept[0],
        )
        assertFalse(KEY in kept.single(), kept[0])
        assertEquals(listOf<Byte>(7, 8), dir.resolve(FINAL_SCREEN).readBytes().toList())
    }

    @Test
    fun `the manifest counts the budget's requests, and says when a mode B task left some uncounted`() {
        val options = LiveOptions.of(values())
        val config = LiveConfig.of(mapOf("PA_EVAL_API_KEY" to KEY), mapOf("eval.maxRequests" to "3"))
        val end = LiveEnd(BatchEnd(emptyList(), emptyList(), null), emptyList(), FINGERPRINT)
        val counted =
            listOf(false, true).map { lost ->
                val budget = RequestBudget(3).apply { if (lost) uncounted(2) else spend(2) }
                val manifest = manifestOf(options, TEST_DEVICE, end, BatchGateway(config, budget), "ab".repeat(32))
                manifest.requests to manifest.requestsUncounted
            }
        assertEquals(listOf(2 to false, 2 to true), counted)
    }

    @Test
    fun `a probe opens and reads each task's screen with no gateway, and is not judged`() {
        ready()
        val links = links()
        val report =
            runBlocking { LiveCommand(LiveOptions.of(values()), LiveKind.Probe, links, token, RUN_ID, journals).run() }
        val dir = report.runDir.resolve("read-android-version/a-1")
        val calls = probeCalls(dir.resolve(PROBE).readText())
        assertEquals(listOf("phone_launch", "phone_observe", "phone_observe"), calls.map { it.tool })
        assertEquals(listOf("OK", "OK", "OK"), calls.map { it.status })
        assertEquals(0, gateway.requestCount)
        val manifest = RunJson.manifestOf(report.runDir, report.runDir.resolve(MANIFEST).readText())
        assertEquals(mapOf("probe" to "true", "tasks" to "read-android-version"), manifest.params)
        assertEquals(listOf(null, null, 0), listOf(manifest.model, manifest.protocol, manifest.requests))
        assertFalse(report.runDir.resolve("summary.json").exists())
        assertTrue(adb.lines.none { it.startsWith("reverse") && "tcp:${gateway.port}" in it }, adb.lines.toString())
        assertTrue(adb.lines.any { it.startsWith("reverse --no-rebind tcp:") }, adb.lines.toString())
    }

    @Test
    fun `a batch is made without running adb, and its run id is the time to the second and six random characters`() {
        val config = LiveConfig.of(mapOf("PA_EVAL_API_KEY" to KEY), mapOf("eval.maxRequests" to "1"))
        // The adb named does not exist: making the batch must not run it.
        assertNotNull(liveCommand(LiveOptions.of(values()), LiveKind.Tasks(config), now = Instant.EPOCH))
        val id = runId(Instant.parse("2026-11-23T01:02:03.987Z"))
        assertTrue(Regex("20261123T010203Z-[a-z0-9]{6}").matches(id), id)
    }

    @Test
    fun `what the last batch left is read from the journal directory, not from where the runs go, before adb`() {
        Files.createDirectories(journals)
        Files.writeString(journals.resolve("pending-teardown-emulator-5554.json"), "{}")
        val failure =
            assertThrows<HarnessException> {
                runBlocking {
                    LiveCommand(
                        LiveOptions.of(values()),
                        LiveKind.Probe,
                        links(),
                        token,
                        RUN_ID,
                        journals,
                    ).run()
                }
            }
        assertTrue("$journals" in "${failure.message}", failure.message)
        assertEquals(emptyList<String>(), adb.lines)
    }

    @Test
    fun `the checkout's tasks and rules are read before adb, and files that do not load stop the batch`() {
        val broken = Files.createDirectories(root.resolve("tasks"))
        Files.writeString(broken.resolve("broken.yaml"), "id: broken\n")
        val rules = Files.writeString(root.resolve("rules.md"), "# no table\n")
        val cells =
            mapOf(
                "eval.tasksDir" to broken.toString() to "broken.yaml",
                "eval.tasksDir" to root.resolve("gone").toString() to "cannot read the tasks: ",
                "eval.policyRules" to rules.toString() to "policy-rules.md has no rows",
            )
        for ((value, expected) in cells) {
            val options = LiveOptions.of(values() + value)
            val failure =
                assertThrows<HarnessException> {
                    runBlocking { LiveCommand(options, LiveKind.Probe, links(), token, RUN_ID, journals).run() }
                }
            assertTrue(expected in "${failure.message}", "$value: ${failure.message}")
        }
        assertEquals(emptyList<String>(), adb.lines)
    }

    @Test
    fun `the gateway's key is handed out for every request, and a refusal changes nothing`() =
        runBlocking {
            val key = GatewayKey(Secret(KEY))
            val credential = Credential.ApiKey(SecretRef("eval-gateway"))
            assertEquals(KEY, key.secret(credential, null).value)
            key.refused(credential, SecretValue(KEY))
            assertEquals(KEY, key.secret(credential, SecretValue(KEY)).value)
        }

    @Test
    fun `a request's images are read from the computer's session, and a missing one is an IOException`() =
        runBlocking {
            val files = SessionFiles(FileStoragePort(root), StoragePath("pc"))
            val ref = files.blobs.put(byteArrayOf(7, 8))
            val source = blobs(files)
            assertEquals(listOf<Byte>(7, 8), source.bytes(ref).toList())
            val other = BlobRef("0".repeat(64))
            val missing = assertThrows<FileNotFoundException> { runBlocking { source.bytes(other) } }
            assertTrue("no blob" in "${missing.message}", missing.message)
        }

    @Test
    fun `the build check's model has no blob to read`() {
        val ref = BlobRef("0".repeat(64))
        val missing = assertThrows<FileNotFoundException> { runBlocking { NO_BLOBS.bytes(ref) } }
        assertEquals("no blob $ref before any run", missing.message)
    }

    private fun values() =
        mapOf(
            "eval.device" to "emulator-api36-play",
            "eval.serial" to "emulator-5554",
            "eval.testDevices" to "emulator-5554",
            "eval.adb" to "/nowhere/adb",
            "eval.apk" to apk.toString(),
            "eval.tasks" to "read-android-version",
            "eval.modes" to "A",
            "eval.runs" to root.resolve("runs").toString(),
            "eval.commit" to "0123456789abcdef0123456789abcdef01234567",
            "eval.dirty" to "false",
            "eval.tasksDir" to TASKS.toString(),
            "eval.devicesDir" to DEVICES.toString(),
            "eval.policyRules" to POLICY_RULES.toString(),
            "eval.files" to TASKS.resolve("files").toString(),
        )

    private companion object {
        const val INSTALLED = "/data/app/~~a1b2==/dev.phoneagent-c3d4==/base.apk"
        const val KEY = "fake-gateway-key-for-the-leak-test"
        const val RUN_ID = "20261123T000000Z-abc123"
        const val FINGERPRINT = "google/sdk_gphone64_arm64/emu64a:16/BP22/1:userdebug/dev-keys"
        const val LAUNCHER = "com.google.android.apps.nexuslauncher"
        const val BOUND = "     Bound services:{Service[label=PhoneAgent screen control]}\n     Crashed services:{}\n"
        const val UNBOUND = "     Bound services:{}\n     Crashed services:{}\n"
        val ANIMATIONS =
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
                .map { SettingKey(Namespace.GLOBAL, it) }

        /** The start of each chunk of [answerOf], up to its choices. */
        const val CHUNK = """{"id":"c","object":"chat.completion.chunk","created":1,"model":"gpt-6-luna","choices":"""

        /** One answer of [text], as Chat Completions streams it. */
        fun answerOf(text: String) =
            listOf(
                CHUNK + """[{"index":0,"delta":{"role":"assistant","content":"$text"},"finish_reason":null}]}""",
                CHUNK + """[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
                "[DONE]",
            ).joinToString("") { "data: $it\n\n" }

        fun bundle(vararg values: String) = "Result: Bundle[{${values.joinToString(", ")}}]\n"

        fun status(
            state: String,
            port: Int,
            serving: Boolean = false,
        ) = bundle("state=$state", "enabled=true", "paired=true", "port=$port", "serving=$serving")
    }
}
