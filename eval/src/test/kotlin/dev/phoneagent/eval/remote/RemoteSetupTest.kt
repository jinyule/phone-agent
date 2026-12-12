package dev.phoneagent.eval.remote

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.eval.mcp.Discovery
import dev.phoneagent.eval.mcp.JvmPhone
import dev.phoneagent.eval.mcp.JvmPhoneTasks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/** Mode A's tools and setup on the computer. */
@Timeout(60)
@Suppress("InjectDispatcher") // The loop runs in real time.
class RemoteSetupTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val phones = mutableListOf<JvmPhone>()
    private val parts = assemble(FakeChatModel(info = JvmPhone.NO_VISION), JvmPhone.PRODUCT)
    private val built: List<Tool> = parts.registry.tools
    private val ours = phoneTools(built).map { McpTool.of(it).toJson() }
    private val discovery = Discovery(listOf("2026-07-28"), McpInstructions.text(INSTRUCTIONS))
    private val tasks = TaskTools.listed(ClientConfig()).map { it.toJson() }

    @AfterEach
    fun stop() {
        phones.forEach(JvmPhone::close)
        scope.cancel()
    }

    private fun phone(phoneTasks: PhoneTasks? = null): JvmPhone =
        JvmPhone(phoneTasks = phoneTasks).also { phones += it }

    private fun mismatch(listed: List<JsonObject>): String =
        "${assertThrows<BuildMismatchException> { checkSameBuild(built, discovery, listed) }.message}"

    private fun JsonObject.with(
        key: String,
        value: String,
    ): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))

    @Test
    fun `the phone's tools are the PHONE group and hand_to_user, in order`() {
        assertEquals(
            listOf(
                "phone_observe",
                "phone_apps",
                "phone_wait",
                "phone_tap",
                "phone_type",
                "phone_scroll",
                "phone_swipe",
                "phone_key",
                "phone_launch",
                "phone_intent",
                "hand_to_user",
            ),
            phoneTools(built).map { it.def.name },
        )
    }

    @Test
    fun `a phone of this build that lists no task-level tools fails the check, since the harness calls them`() {
        val listed = runBlocking { phone().client().tools() }
        assertEquals(ours.map { it.toString() }, listed.map { it.toString() })
        assertTrue("[] of the task-level tools" in mismatch(listed), mismatch(listed))
    }

    @Test
    fun `a phone of this build that serves the task-level tools passes the check`() {
        val listed = runBlocking { phone(JvmPhoneTasks()).client().tools() }
        assertEquals(
            TaskTools.names,
            listed
                .takeLast(TaskTools.names.size)
                .map {
                    "${it["name"]?.jsonPrimitive?.content}"
                }.toSet(),
        )
        assertDoesNotThrow { checkSameBuild(built, discovery, listed) }
    }

    @Test
    fun `a description that differs is another build, and the tool is named, not its text`() {
        val listed = ours.mapIndexed { n, tool -> if (n == 3) tool.with("description", "点一下") else tool }
        val message = mismatch(listed)
        assertTrue("phone_tap" in message, message)
        assertTrue("点一下" !in message, message)
    }

    @Test
    fun `any other field that differs is another build`() {
        val schema = ours.mapIndexed { n, tool -> if (n == 0) tool.with("inputSchema", "{}") else tool }
        assertTrue("phone_observe" in mismatch(schema))
        val annotations = ours.mapIndexed { n, tool -> if (n == 10) tool.with("annotations", "{}") else tool }
        assertTrue("hand_to_user" in mismatch(annotations))
        assertTrue("phone_apps" in mismatch(listOf(ours[0]) + ours.drop(2) + ours[1]))
    }

    @Test
    fun `each task-level tool the harness calls is checked on its own, with the phone's longest wait`() {
        assertDoesNotThrow { checkSameBuild(built, discovery, ours + tasks) }
        assertDoesNotThrow { checkSameBuild(built, discovery, tasks.reversed() + ours) }
        val longer = TaskTools.listed(ClientConfig(maxWaitMs = 120_000)).map { it.toJson() }
        assertDoesNotThrow { checkSameBuild(built, discovery, ours + longer) }
        for ((n, name) in listOf("task_run", "task_status", "task_wait", "task_cancel").withIndex()) {
            val changed = tasks.mapIndexed { at, tool -> if (at == n) tool.with("description", "别的") else tool }
            val message = mismatch(ours + changed)
            assertEquals("the phone's tool $name is not this checkout's", message)
            assertTrue("别的" !in message, message)
            val missing = mismatch(ours + tasks.filterIndexed { at, _ -> at != n })
            assertTrue("3 in all" in missing && name in missing.substringAfter("this checkout"), missing)
        }
        assertTrue("5 in all" in mismatch(ours + tasks + tasks[0]))
        val task = { name: String -> buildJsonObject { put("name", name) } }
        assertTrue("lists 12 tools" in mismatch(ours + tasks + task("task_other")))
        assertTrue("phone_observe" in mismatch(tasks + ours.drop(1)))
    }

    @Test
    fun `a task_wait whose longest wait no phone can be set to is another build`() {
        val wait = tasks[2]
        val schema = wait["inputSchema"] as JsonObject
        val properties = schema["properties"] as JsonObject
        val timeout = properties["timeoutMs"] as JsonObject
        for (maximum in listOf(JsonPrimitive(999), JsonPrimitive("30000"), JsonPrimitive(Long.MAX_VALUE))) {
            val bounded = JsonObject(properties + ("timeoutMs" to JsonObject(timeout + ("maximum" to maximum))))
            val other = JsonObject(wait + ("inputSchema" to JsonObject(schema + ("properties" to bounded))))
            assertEquals(WAIT_DIFFERS, mismatch(ours + tasks.take(2) + other + tasks[3]), "$maximum")
        }
        val unbound = JsonObject(wait + ("inputSchema" to JsonObject(emptyMap())))
        assertEquals(WAIT_DIFFERS, mismatch(ours + tasks.take(2) + unbound + tasks[3]))
    }

    @Test
    fun `a task_wait that shows no longest wait, at any level of its schema, is another build`() {
        val wait = tasks[2]
        val schema = wait["inputSchema"] as JsonObject
        val properties = schema["properties"] as JsonObject
        val timeout = properties["timeoutMs"] as JsonObject
        val text = JsonPrimitive("x")

        fun timeoutAs(value: JsonElement?): JsonObject {
            val others = properties.filterKeys { it != "timeoutMs" }
            val shown = if (value == null) others else others + ("timeoutMs" to value)
            return JsonObject(schema + ("properties" to JsonObject(shown)))
        }

        val schemas =
            listOf(
                text,
                JsonObject(schema + ("properties" to text)),
                timeoutAs(null),
                timeoutAs(text),
                timeoutAs(JsonObject(timeout.filterKeys { it != "maximum" })),
                timeoutAs(JsonObject(timeout + ("maximum" to JsonObject(emptyMap())))),
                timeoutAs(JsonObject(timeout + ("maximum" to JsonPrimitive(true)))),
            )
        for (shown in schemas) {
            val other = JsonObject(wait + ("inputSchema" to shown))
            assertEquals(WAIT_DIFFERS, mismatch(ours + tasks.take(2) + other + tasks[3]), "$shown")
        }
    }

    @Test
    fun `a listing without a name, or with one that is not a string, is no task tool and is checked`() {
        val nameless = JsonObject(emptyMap())
        val named = buildJsonObject { put("name", buildJsonObject { put("task_run", true) }) }
        assertTrue("lists 12 tools" in mismatch(ours + nameless))
        assertTrue("lists 12 tools" in mismatch(ours + named))
        for (name in listOf(JsonPrimitive(5), JsonNull)) {
            assertTrue("lists 12 tools" in mismatch(ours + tasks + JsonObject(mapOf("name" to name))), "$name")
        }
    }

    @Test
    fun `a tool more or less is another build`() {
        assertTrue("lists 10 tools, this checkout 11" in mismatch(ours.dropLast(1)))
        assertTrue("lists 12 tools" in mismatch(ours + ours[0]))
    }

    @Test
    fun `other instructions are another build`() {
        val other = Discovery(discovery.versions, "（说明）")
        val failure = assertThrows<BuildMismatchException> { checkSameBuild(built, other, ours) }
        assertTrue("instructions" in "${failure.message}")
    }

    @Test
    fun `the computer's tools are the remote phone tools and the local end_not_done`() {
        val run = RemoteRun()
        val tools = remoteTools(built, phone().client(), run, waitForUserMs = 60_000)
        assertEquals(phoneTools(built).map { it.def.name } + "end_not_done", tools.map { it.def.name })
        assertTrue(tools.dropLast(1).all { it is RemoteTool })
        val tap = built.single { it.def.name == "phone_tap" }
        assertEquals(tap.timeoutMs + 60_000 + MARGIN_MS, tools.single { it.def.name == "phone_tap" }.timeoutMs)
        assertSame(built.single { it.def.name == "end_not_done" }, tools.last())
    }

    private fun setup(
        model: FakeChatModel,
        stops: MutableList<ModelError>,
    ) = remoteSetup(
        TaskId("pc-task"),
        SessionFiles(InMemoryStoragePort(), StoragePath("sessions/pc")),
        model,
        assemble(model, JvmPhone.PRODUCT),
        remoteTools(built, phone().client(), RemoteRun(), ClientConfig.DEFAULT_WAIT_FOR_USER_MS),
        steps = 7,
        stop = { stops += it },
    )

    @Test
    fun `the setup passes every call, has no screen, tells the instructions and caps the steps`() {
        val setup = setup(FakeChatModel(), mutableListOf())
        assertSame(PassThroughPolicy, setup.policy)
        assertNull(setup.screen)
        assertNull(setup.rules)
        assertEquals(INSTRUCTIONS, setup.plan.system)
        assertEquals(setup.registry.manifest, setup.plan.tools)
        assertEquals(phoneTools(built).map { it.def.name } + "end_not_done", setup.plan.tools.map { it.name })
        assertEquals(7, setup.config.maxStepsPerTurn)
    }

    private fun turnOf(
        model: FakeChatModel,
        stops: MutableList<ModelError>,
    ): TurnEnded =
        runBlocking {
            val setup = setup(model, stops)
            val loop = AgentLoop.start(setup, SessionId("s"), TaskStarted(SecurityLevel.STANDARD, false), scope)
            loop.followup(UserInput(listOf(Part.Text("打开设置"))))
            val ended =
                withTimeout(20.seconds) {
                    var ended: TurnEnded? = null
                    while (ended == null) {
                        delay(20)
                        ended = SessionStore.read(setup.files).records.firstNotNullOfOrNull { it.event as? TurnEnded }
                    }
                    ended
                }
            loop.stop(StopCause.USER)
            withTimeout(20.seconds) { loop.phase.first { it is Phase.Stopped } }
            ended
        }

    @Test
    fun `a rate limit is not retried, the turn fails and the batch is told`() {
        val model = FakeChatModel().fails(ModelError.RateLimited(1_000)).answers("好了")
        val stops = mutableListOf<ModelError>()
        assertEquals(TurnEndReason.FAILED, turnOf(model, stops).reason)
        assertEquals(1, model.requests.size)
        assertTrue(stops.single() is ModelError.RateLimited)
    }

    @Test
    fun `a spent quota stops the batch too`() {
        val model = FakeChatModel().fails(ModelError.QuotaExceeded("用完了")).answers("好了")
        val stops = mutableListOf<ModelError>()
        assertEquals(TurnEndReason.FAILED, turnOf(model, stops).reason)
        assertEquals(1, model.requests.size)
        assertTrue(stops.single() is ModelError.QuotaExceeded)
    }

    @Test
    fun `any other failure is not retried either, and does not stop the batch`() {
        val model = FakeChatModel().fails(ModelError.Server(503, "busy")).answers("好了")
        val stops = mutableListOf<ModelError>()
        assertEquals(TurnEndReason.FAILED, turnOf(model, stops).reason)
        assertEquals(1, model.requests.size)
        assertTrue(stops.isEmpty())
    }
}

private const val WAIT_DIFFERS = "the phone's tool task_wait is not this checkout's"
