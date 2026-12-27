package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.assembly.assembleClient
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.openai.OpenAiAdapters
import dev.phoneagent.core.model.openai.WireOptions
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.AppCatalog
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskHandle
import dev.phoneagent.core.protocol.TaskRunOutcome
import dev.phoneagent.core.protocol.TaskRunRequest
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import dev.phoneagent.core.tools.SystemPrompt
import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AdbCommand
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.deviceWords
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.mcp.JvmPhone
import dev.phoneagent.eval.mcp.JvmPorts
import dev.phoneagent.eval.mcp.Secret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.serializer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes

/**
 * A phone in the JVM, as a batch reaches it: adb commands act on and read its [settings], files and
 * apps, by their words, so that a command the harness would get wrong gets a wrong answer; the tool
 * server is core's ([JvmPhone]), and `task_run` runs the product's own agent, over core's OpenAI
 * adapter with the model the debug config set, on [screen]. Its logs are under [root], as an app's
 * files are. Commands it does not know fail. The device knows no contacts and no alarms.
 */
@Suppress("InjectDispatcher") // Real sockets: the loop and the server need real threads.
internal class SimPhone(
    private val root: Path,
    token: Secret,
) : Adb,
    AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val storage = FileStoragePort(root)
    private val files = mutableMapOf<String, ByteArray>()

    /** The files the media store has pending, as it does each pushed one until it is scanned. */
    private val pending = mutableSetOf<String>()
    private val mapped = mutableMapOf("reverse" to mutableSetOf<String>(), "forward" to mutableSetOf())
    private var installed = ByteArray(0)
    private var serving = false
    private var model: JsonObject? = null
    private val app = AppTasks()

    /** Every command's words, in order. */
    val commands: MutableList<List<String>> = mutableListOf()

    /** The settings, `<namespace>/<key>` to value; an unset one is not there. */
    val settings: MutableMap<String, String> =
        mutableMapOf(
            "system/screen_off_timeout" to "60000",
            "global/window_animation_scale" to "1.0",
            "global/transition_animation_scale" to "1.0",
            "global/animator_duration_scale" to "1.0",
            "global/stay_on_while_plugged_in" to "0",
        )

    /** What the display shows: a settings app, and a file app that deletes the file pressed last. */
    val screen: SimScreen =
        SimScreen(
            assembleClient(ProductConfig(PRODUCT_OWN_PACKAGES, PRODUCT_OWN_LABELS)).analyzer,
            mapOf(SETTINGS to ::settingsRows, FILES to ::fileRows),
        )
    private var picked: String? = null

    private val server =
        JvmPhone(
            instructions = McpInstructions.text(McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT)),
            phoneTasks = app,
            ports = JvmPorts(screen, token, storage),
        )

    private fun settingsRows(): List<SimRow> =
        listOf(
            SimRow(ElementRole.TEXT, "Android version"),
            SimRow(ElementRole.TEXT, RELEASE),
            SimRow(ElementRole.RADIO, "1 minute") { settings["system/screen_off_timeout"] = "60000" },
            SimRow(ElementRole.OTHER, "Accessibility"),
        )

    private fun fileRows(): List<SimRow> =
        (files.keys - pending).map { name -> SimRow(ElementRole.OTHER, name) { picked = name } } +
            SimRow(ElementRole.BUTTON, "Delete") { picked?.let(files::remove) }

    init {
        scope.launch {
            while (true) {
                delay(RELOAD_MS)
                screen.reload()
            }
        }
    }

    override fun run(command: AdbCommand): AdbOutput = run(command.args, command.stdin)

    /** Runs the adb command of [args] (after `-s <serial>`) with [stdin]. */
    @Synchronized
    fun run(
        args: List<String>,
        stdin: ByteArray?,
    ): AdbOutput {
        val words = if (args[0] in DEVICE_SIDE) deviceWords(args) else args
        commands += words
        return when (words[0]) {
            "reverse", "forward" -> port(words)
            "install" -> out("Success\n").also { installed = Files.readAllBytes(Path.of(words.last())) }
            "push" -> pushed(words[2].substringAfterLast('/'), Path.of(words[1]))
            "settings" -> setting(words.drop(1))
            "content" -> content(words, stdin)
            "run-as" -> appFiles(words.drop(2))
            "pidof" -> if (words[1] == "dev.phoneagent") out("4242\n") else out("", exit = 1)
            "getprop" -> out(PROPERTIES[words[1]].orEmpty() + "\n")
            else -> out(checkNotNull(system[words.take(2).joinToString(" ")]) { "the phone knows no $words" }(words))
        }
    }

    private fun pushed(
        name: String,
        from: Path,
    ): AdbOutput {
        files[name] = Files.readAllBytes(from)
        pending += name
        return out("")
    }

    /** The media store: `scan_file` lists a file that was pending; a query says whether one is. */
    private fun media(words: List<String>): AdbOutput {
        val name = words.last().substringAfterLast('/').removeSuffix("'")
        if (words[1] == "call") {
            pending -= name
            return bundle("android.intent.extra.STREAM=Supplier{VAL_PARCELABLE@64+128}")
        }
        return out(if (name in files) "Row: 0 is_pending=${if (name in pending) 1 else 0}\n" else "No result found.\n")
    }

    private fun port(words: List<String>): AdbOutput {
        val ports = mapped.getValue(words[0])
        return when (words[1]) {
            "--list" -> out(ports.joinToString("") { "UsbFfs $it $it\n" })
            "--remove" -> out("", exit = if (ports.remove(words[2])) 0 else 1)
            else -> out("", exit = if (ports.add(words[2])) 0 else 1)
        }
    }

    private fun setting(words: List<String>): AdbOutput {
        val key = "${words[1]}/${words[2]}"
        when (words[0]) {
            "get" -> return out("${settings[key]}\n")
            "put" -> settings[key] = words[3]
            "delete" -> settings.remove(key)
        }
        return out("")
    }

    private fun content(
        words: List<String>,
        stdin: ByteArray?,
    ): AdbOutput {
        val uri = words[words.indexOf("--uri") + 1]
        val method = words.getOrNull(words.indexOf("--method") + 1).takeIf { "--method" in words }
        return when {
            uri.startsWith("content://media") -> {
                media(words)
            }

            words[1] == "query" -> {
                out("No result found.\n")
            }

            uri.endsWith("/config") -> {
                out("").also {
                    model =
                        Json.parseToJsonElement(checkNotNull(stdin).decodeToString()).jsonObject
                }
            }

            uri.endsWith("/status") -> {
                out(modelStatus())
            }

            uri.endsWith("/prompt") -> {
                out(app.prompt())
            }

            uri.endsWith("/apps") -> {
                out(appsReport())
            }

            method == "answer" -> {
                bundle("outcome=${app.answer(Json.parseToJsonElement(words.last()).jsonObject)}")
            }

            method == "status" -> {
                bundle(*serverStatus())
            }

            else -> {
                bundle("result=ok").also {
                    if (method !=
                        "confirm"
                    ) {
                        serving = method == "enable" || method == "pair"
                    }
                }
            }
        }
    }

    private fun serverStatus(): Array<String> =
        arrayOf(
            "state=${if (serving) "listening" else "off"}",
            "enabled=$serving",
            "paired=$serving",
            "port=${server.endpoint.port}",
            "serving=$serving",
        )

    private fun modelStatus(): String =
        buildJsonObject {
            put("state", "passed")
            put("nonce", checkNotNull(model).getValue("nonce"))
            put("retries", checkNotNull(model).getValue("retries"))
        }.toString() + "\n"

    /**
     * What the commands that only read the device, or start or stop something on it, print, by their
     * first two words; each is given all of its words.
     */
    private val system: Map<String, (List<String>) -> String> =
        mapOf<String, (List<String>) -> String>(
            "pm list" to { APPS.joinToString("") { app -> "package:${app.packageName}\n" } },
            "pm path" to { "package:$INSTALLED\n" },
            "pm clear" to { "Success\n" },
            "sha256sum $INSTALLED" to { sha256() + "  $INSTALLED\n" },
            "dumpsys accessibility" to { accessibility() },
            "dumpsys window" to { "  mCurrentFocus=Window{1 u0 ${screen.latest.pkg}/.Main}\n" },
            "dumpsys alarm" to { "Current Alarm Manager state:\n" },
            "dumpsys package" to { "  Packages:\n    versionName=1.2.3\n" },
            "wm size" to { "Physical size: 1080x2400\n" },
            "wm density" to { "Physical density: 420\n" },
            "ls -1" to { files.keys.joinToString("") { name -> "$name\n" } },
            "rm -r" to { words -> "".also { files -= words.last().substringAfterLast('/') } },
            "input keyevent" to { words -> "".also { if (words.last() == "KEYCODE_HOME") goHome() } },
        ) + SILENT.associateWith { { _: List<String> -> "" } }

    private fun goHome() {
        screen.home()
        runBlocking { screen.snapshot(SnapshotOptions()) }
    }

    private fun accessibility(): String {
        val on = SERVICE in settings["secure/enabled_accessibility_services"].orEmpty()
        val bound = if (on) "Service[label=PhoneAgent screen control]" else ""
        return "     Bound services:{$bound}\n     Crashed services:{}\n"
    }

    private fun sha256() = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(installed))

    /** `ls` and `tar` of the app's files. */
    private fun appFiles(words: List<String>): AdbOutput =
        if (words[0] == "ls") listed(words.last()) else tarred(root.resolve(words.last()))

    private fun listed(path: String): AdbOutput {
        val names = root.resolve(path.removePrefix("files/")).toFile().list()
        return if (names == null) {
            out("", exit = 1, stderr = "ls: $path: No such file or directory")
        } else {
            out(names.sorted().joinToString("") { "$it\n" })
        }
    }

    private fun tarred(top: Path): AdbOutput {
        val packed =
            Files.walk(top).use { it.toList() }.sorted().map { path ->
                val name = root.relativize(path).toString()
                if (path.isDirectory()) entry("$name/", '5') else longName(name) + entry(name, data = path.readBytes())
            }
        return AdbOutput(0, tar(*packed.toTypedArray()), "")
    }

    override fun close() {
        server.close()
        scope.cancel()
    }

    /**
     * The app's tasks: its own of `task_run`, over the model the debug config set, and the one the
     * computer's calls run in, which the phone shows while it is open.
     */
    private inner class AppTasks : PhoneTasks {
        private var own: Task? = null

        override suspend fun run(request: TaskRunRequest): TaskRunOutcome {
            val config = model ?: return TaskRunOutcome.Unavailable(TaskRunOutcome.Unavailable.Reason.NO_MODEL)
            val sessions = root.resolve("sessions")
            val n = 1 + (sessions.toFile().list()?.size ?: 0)
            val files = SessionFiles(storage, StoragePath("sessions/run$n"))
            val retries = config.getValue("retries").jsonPrimitive.int
            val product = ProductConfig(PRODUCT_OWN_PACKAGES, PRODUCT_OWN_LABELS, retries = retries)
            val assembly = assemble(chatModel(config, files), product)
            val setup = assembly.setup(TaskId("run-$n"), files, screen, surfaces = null, apps = Catalog)
            val limited = setup.copy(config = setup.config.copy(maxStepsPerTurn = checkNotNull(request.maxSteps)))
            val started = TaskStarted(SecurityLevel.STANDARD, request.unattended)
            val loop = AgentLoop.start(limited, SessionId("run$n"), started, scope)
            loop.followup(UserInput(listOf(Part.Text(request.prompt))))
            loop.phase.first { it != Phase.Idle }
            val task =
                Task(loop.id, files, { loop }) {
                    loop.stop(StopCause.USER)
                    loop.phase.first { it is Phase.Stopped }
                }
            own = task
            return TaskRunOutcome.Started(task)
        }

        override fun find(id: TaskId): Task? =
            own?.takeIf { it.id == id }
                ?: server.launches.find { it.setup.taskId == id }?.let { launch ->
                    Task(id, launch.setup.files, { checkNotNull(server.tasks.latest.value) }) { server.tasks.end(id) }
                }

        private fun shown(): Task? = server.tasks.openTask?.let(::find) ?: own

        fun prompt(): String =
            buildJsonObject {
                val task = shown()
                put("task", task?.id?.value)
                when (val asked = task?.asked()) {
                    is ApprovalAsked -> {
                        putJsonObject("prompt") {
                            put("kind", "confirm")
                            put("id", Json.encodeToJsonElement(serializer<PromptId>(), asked.promptId))
                            put("card", Json.encodeToJsonElement(serializer<ConfirmCard>(), asked.card))
                        }
                    }

                    is HandoffStarted -> {
                        putJsonObject("prompt") {
                            put("kind", "handoff")
                            put("id", Json.encodeToJsonElement(serializer<PromptId>(), asked.promptId))
                            put("handoff", Json.encodeToJsonElement(serializer<HandoffKind>(), asked.kind))
                            put("reason", asked.reason)
                        }
                    }

                    else -> {
                        put("prompt", JsonNull)
                    }
                }
            }.toString()

        fun answer(request: JsonObject): String {
            val reply = REPLIES.getValue(request.getValue("reply").jsonPrimitive.content)
            val id = Json.decodeFromJsonElement(serializer<PromptId>(), request.getValue("id"))
            val task = find(TaskId(request.getValue("task").jsonPrimitive.content))
            val taken = task?.runtime()?.answer(id, reply) == true
            return if (taken) "answered" else "closed"
        }
    }

    /** Task [id] of [runtime], its log in [files]; [end] stops it. */
    private class Task(
        override val id: TaskId,
        private val files: SessionFiles,
        val runtime: () -> TaskRuntime,
        private val end: suspend () -> Unit,
    ) : TaskHandle {
        override val phase: StateFlow<Phase> get() = runtime().phase

        override suspend fun log(): SessionLog = SessionStore.read(files)

        override suspend fun cancel() = end()

        /** What the task waits on its user for: the record of a card, or of a handoff. */
        fun asked(): SessionEvent? {
            val waiting = (phase.value as? Phase.Waiting)?.promptId ?: return null
            return runBlocking { log() }.records.map { it.event }.lastOrNull {
                (it as? ApprovalAsked)?.promptId == waiting || (it as? HandoffStarted)?.promptId == waiting
            }
        }
    }

    private object Catalog : AppCatalog {
        override suspend fun apps(): List<AppEntry> = APPS
    }

    companion object {
        /** The release the phone's settings app shows. */
        const val RELEASE = "16"
        private const val RELOAD_MS = 300L
        private const val SETTINGS = "com.android.settings"
        private const val FILES = "com.google.android.documentsui"
        private val REPLIES =
            mapOf("approve" to UserReply.Approve, "reject" to UserReply.Reject, "decline" to UserReply.Decline)
        private const val SERVICE = "dev.phoneagent/dev.phoneagent.app.service.AgentAccessibilityService"
        private const val INSTALLED = "/data/app/~~a1b2==/dev.phoneagent-c3d4==/base.apk"
        private val SILENT = listOf("wm dismiss-keyguard", "am force-stop", "am start", "logcat -d", "screencap -p")
        private val DEVICE_SIDE = setOf("shell", "exec-out")
        private val PROPERTIES =
            mapOf(
                "ro.build.version.sdk" to "36",
                "ro.build.version.release" to RELEASE,
                "ro.build.fingerprint" to "google/sdk_gphone64_arm64/emu64a:16/BP22/1:userdebug/dev-keys",
                "ro.boot.qemu" to "1",
            )
        private val APPS =
            listOf(
                AppEntry(SETTINGS, "Settings", true),
                AppEntry("com.google.android.contacts", "Contacts", true),
                AppEntry("com.google.android.deskclock", "Clock", true),
                AppEntry(FILES, "Files", true),
                AppEntry("com.android.chrome", "Chrome", true),
                AppEntry("com.google.android.apps.nexuslauncher", "Launcher", false),
            )

        private fun appsReport(): String =
            buildJsonObject {
                putJsonArray("apps") { for (app in APPS) add(Json.encodeToJsonElement(serializer<AppEntry>(), app)) }
            }.toString()

        private fun bundle(vararg values: String) = out("Result: Bundle[{${values.joinToString(", ")}}]\n")

        /** The model the app builds of the saved [config], reading [files]' blobs. */
        private fun chatModel(
            config: JsonObject,
            files: SessionFiles,
        ) = config.getValue("apiKey").jsonPrimitive.content.let { key ->
            val profile =
                ProviderProfile(
                    ProviderId("provider"),
                    "provider",
                    ModelProtocol.valueOf(config.getValue("protocol").jsonPrimitive.content),
                    config
                        .getValue("baseUrl")
                        .jsonPrimitive.content
                        .removeSuffix("/"),
                    Credential.ApiKey(SecretRef("provider")),
                )
            val capabilities =
                ModelCapabilities(
                    tools = true,
                    vision = config.getValue("visionImages").jsonPrimitive.boolean,
                    contextTokens = config.getValue("contextTokens").jsonPrimitive.int,
                )
            val name =
                ModelId(
                    config
                        .getValue("models")
                        .jsonObject
                        .getValue("main")
                        .jsonPrimitive.content,
                )
            OpenAiAdapters(GatewayKey(Secret(key)))
                .model(profile, name, capabilities, blobs(files), WireOptions.defaultsFor(profile))
        }
    }
}
