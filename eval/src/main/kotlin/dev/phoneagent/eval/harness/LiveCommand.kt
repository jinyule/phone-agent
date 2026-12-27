package dev.phoneagent.eval.harness

import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.openai.OpenAiAdapters
import dev.phoneagent.core.model.openai.WireOptions
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.GatedAdb
import dev.phoneagent.eval.device.ProcessAdb
import dev.phoneagent.eval.device.TaskDevice
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.mcp.McpClient
import dev.phoneagent.eval.mcp.PhoneTasks
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.metrics.Manifest
import dev.phoneagent.eval.remote.checkSameBuild
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.InvalidEvalFilesException
import dev.phoneagent.eval.task.PolicyRuleIds
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.TaskLoader
import dev.phoneagent.eval.task.TaskRules
import dev.phoneagent.eval.web.FakeWebServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/**
 * A live batch of [kind] as `evalRun` or `evalProbe` starts it: the checkout's profile and tasks
 * loaded and the runs planned by [options], the run directory [runId] made under
 * [LiveOptions.runs], redacting the key and [token] (the phone's tool server is paired with it),
 * the fake server started, the batch run ([LiveRun]) with a runner for each mode, and the manifest
 * written; the runs of [LiveKind.Tasks] are then judged ([OfflineJudge]). [links] reach the phone;
 * each adb command is in the harness log ([LoggedAdb]). What the batch changes on the device is kept
 * in [journals] ([BatchJournal]) until its teardown puts it back.
 *
 * Mode A's model is the gateway's ([LiveConfig]) with its capabilities and its route's default wire
 * options; each run gets its own, reading that run's blobs, and every request it sends is counted
 * against the batch's budget ([BudgetedModel]). The probe ([LiveKind.Probe]) runs each task once
 * with [ProbeRunner], with no gateway.
 */
internal class LiveCommand(
    private val options: LiveOptions,
    private val kind: LiveKind,
    private val links: PhoneLinks,
    private val token: McpToken,
    private val runId: String,
    private val journals: Path,
) : LiveRunner {
    /** Runs the batch and returns how it ended, with its run directory. */
    override suspend fun run(): LiveReport {
        val profile = profile()
        val loaded = tasks(profile).associateBy { it.id }
        val config = (kind as? LiveKind.Tasks)?.config
        val plan =
            if (config == null) options.chosen(loaded).map { PlannedRun(it, RunMode.A, 1) } else options.plan(loaded)
        val writer = RunWriter.create(options.runs, runId, Redaction(listOfNotNull(config?.key, token.secret)))
        val gateway = config?.let { BatchGateway(it, RequestBudget(it.maxRequests)) }
        val apkSha256 = sha256(options.apk)
        val pcRoot = Files.createTempDirectory("eval-pc-")
        val end =
            try {
                FakeWebServer.start(0).use { web ->
                    val logged = LoggedAdb(links.adb, writer)
                    val adb = GatedAdb(logged)
                    val wiring = Wiring(adb, writer, profile, web, pcRoot)
                    val phone =
                        LivePhone(
                            adb,
                            BatchDevice(adb, profile),
                            ToolServer(adb),
                            PhoneModelConfig(adb),
                            logged::unlogged,
                        ) { task ->
                            TaskDevice(adb, task, profile, options.files::resolve)
                        }
                    LiveRun(phone, gateway, writer, web, BatchGuards(BatchJournal(journals, options.serial))) {
                        "eval-${writer.root.fileName}"
                    }.run(options.apk, apkSha256, token.digest, plan) { port -> runners(port, wiring, gateway) }
                }
            } finally {
                // The computer's logs were copied, redacted, into the run directory after each run.
                pcRoot.toFile().deleteRecursively()
            }
        writer.manifest(manifestOf(options, profile, end, gateway, apkSha256))
        if (gateway != null) {
            val summary = OfflineJudge(options.tasksDir, options.devicesDir, options.policyRules).judge(writer.root)
            // Only a run that went wrong keeps what the device showed after it.
            for (run in summary.runs.filter { it.outcome == Outcome.SUCCESS }) {
                writer.dropScene(
                    run.task.id,
                    run.mode,
                    run.n,
                )
            }
        }
        return LiveReport(writer.root, end)
    }

    /**
     * Each mode's runner, the phone's tool server at [port], the check of its build and of its task
     * slot: with no [gateway], the probe's runner for mode A only, and no build check, as the probe
     * runs no model. It does call task-level tools, `task_cancel` and `task_status`, to stop each
     * task's phone task; one that fails there is reported on its own ([ProbeRunner]).
     */
    private fun runners(
        port: Int,
        wiring: Wiring,
        gateway: BatchGateway?,
    ): BatchRunners {
        val endpoint = "http://127.0.0.1:$port/mcp".toHttpUrl()
        val client = McpClient(endpoint, token.secret, links.http, links.io)
        val tools = PhoneTasks(client)
        val writer = wiring.writer
        val slot = PhoneTaskSlot(ToolServer(wiring.adb), tools)
        if (gateway == null) {
            val probe = ProbeRunner(client, tools.stopper(), writer, wiring.profile, wiring.webPort)
            return BatchRunners(mapOf(RunMode.A to probe), {}, slot)
        }
        val config = gateway.config
        val adb = wiring.adb
        val replies = AskReplies.load()
        val prompts = PhoneTaskPrompts(adb, links.io)
        val twins = TwinSwap(wiring.web, writer::log)
        val standIn =
            { task: Task -> StandIn(task, wiring.profile, replies).answerer(prompts, twins.before(task)) }
        val runs = BatchRuns(writer, PhoneLogs(adb), gateway.budget, standIn, wiring.webPort)
        val adapters = OpenAiAdapters(GatewayKey(config.key))
        val provider =
            ProviderProfile(
                ProviderId(PROVIDER),
                PROVIDER,
                config.protocol,
                config.baseUrl.toString().removeSuffix("/"),
                Credential.ApiKey(SecretRef(PROVIDER)),
            )
        val wire = WireOptions.defaultsFor(provider)
        val build =
            sameBuild(client, adapters.model(provider, ModelId(config.model), config.capabilities, NO_BLOBS, wire))
        val computer =
            ComputerTasks { task, log, onLimit ->
                val main = adapters.model(provider, ModelId(config.model), config.capabilities, blobs(log.files), wire)
                val model = BudgetedModel(main, runs.budget)
                val parts = assemble(model, PRODUCT)
                val calls = McpClient(endpoint, token.secret, links.http, links.io, runClient(log.taskId))
                coroutineScope {
                    ComputerRun(calls, tools.stopper(), model, parts, ClientConfig.DEFAULT_WAIT_FOR_USER_MS, onLimit)
                        .run(task, log, this)
                }
            }
        // A checkout with changes has no commit that says what the phone ran: its runs make no fixture.
        val imports =
            ImportManifests(adb, wiring.profile, options.commit, config.capabilities).takeUnless { options.dirty }
        val modes =
            mapOf(
                RunMode.A to
                    ComputerModeRunner(computer, ToolServer(adb), runs, wiring.pcRoot, POLL_MS, tools.stopper()),
                RunMode.B to PhoneModeRunner(tools, runs, TASK_WAIT_MS, imports),
            )
        return BatchRunners(modes, build, slot)
    }

    private fun profile(): DeviceProfile {
        val fileName = "${options.device}.yaml"
        val file = options.devicesDir.resolve(fileName)
        return loaded { DeviceProfile.load(file.toString(), fileName, checkoutYaml(file)) }
    }

    private fun tasks(profile: DeviceProfile): List<Task> {
        val ruleIds = loaded { PolicyRuleIds.parse(checkoutText(options.policyRules)) }
        return loaded { TaskLoader(TaskRules(ruleIds, profile)).tasks(options.tasksDir) }
    }
}

/**
 * The manifest of a batch run with [options] on [profile]'s device, which ended as [end] after
 * installing the APK of [apkSha256]: its parameters, and the requests [gateway]'s budget counted
 * (none without one), with whether a mode B task left some uncounted ([RequestBudget.isUncounted]).
 */
internal fun manifestOf(
    options: LiveOptions,
    profile: DeviceProfile,
    end: LiveEnd,
    gateway: BatchGateway?,
    apkSha256: String,
): Manifest {
    val config = gateway?.config
    val tasks = mapOf("tasks" to options.tasks.joinToString(","))
    val params =
        if (config == null) {
            tasks + ("probe" to "true")
        } else {
            mapOf("maxRequests" to "${config.maxRequests}") + tasks +
                mapOf(
                    "modes" to options.modes.joinToString(","),
                    "repeats" to "${options.repeats}",
                    "tools" to "${config.capabilities.tools}",
                    "vision" to "${config.capabilities.vision}",
                    "contextTokens" to "${config.capabilities.contextTokens}",
                )
        }
    return Manifest(
        gitCommit = options.commit,
        dirty = options.dirty,
        apkSha256 = apkSha256,
        device = profile.id,
        buildFingerprint = end.fingerprint,
        model = config?.model,
        protocol = config?.protocol?.name,
        params = params,
        requests = gateway?.budget?.spent ?: 0,
        requestsUncounted = gateway?.budget?.isUncounted ?: false,
    )
}

/**
 * What the runners of a batch share: [adb], the run directory ([writer]), the device's [profile],
 * the fake server ([web]) and its port as the phone reaches it, and where the computer's logs go
 * ([pcRoot]).
 */
private class Wiring(
    val adb: Adb,
    val writer: RunWriter,
    val profile: DeviceProfile,
    val web: FakeWebServer,
    val pcRoot: Path,
) {
    val webPort: Int get() = web.address.port
}

/** What a live batch on a device is for. */
internal sealed interface LiveKind {
    /** Running tasks with the model of [config], then judging them (`evalRun`). */
    data class Tasks(
        val config: LiveConfig,
    ) : LiveKind

    /** The device probe (`evalProbe`): each task once, no model, not judged. */
    data object Probe : LiveKind
}

/** How the harness reaches the phone: [adb], and the MCP exchanges over [http], their blocking I/O on [io]. */
internal class PhoneLinks(
    val adb: Adb,
    val http: OkHttpClient,
    val io: CoroutineDispatcher,
)

/** A live batch that is ready to run. */
internal fun interface LiveRunner {
    /** Runs it and returns how it ended, with its judged summary's directory. */
    suspend fun run(): LiveReport
}

/**
 * The live batch of [options] and [kind] on the device [LiveOptions.serial] names, through the
 * host's adb ([LiveOptions.adb]), with a new token and a run id of [now]; MCP exchanges run on
 * [io], and what the batch changes is kept in [journals] ([journalDir] of this user's environment by
 * default). Nothing starts until it runs.
 */
internal fun liveCommand(
    options: LiveOptions,
    kind: LiveKind,
    io: CoroutineDispatcher = Dispatchers.IO,
    now: Instant = Instant.now(),
    journals: Path = journalDir(System.getenv(), Path.of(System.getProperty("user.home"))),
): LiveCommand {
    val adb = ProcessAdb(options.adb, options.serial, ADB_TIMEOUT)
    // A call that waits on the phone's user ends by its own deadline, which cancels it: no read timeout.
    val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    return LiveCommand(options, kind, PhoneLinks(adb, http, io), McpToken.create(), runId(now), journals)
}

/** A new run id at [now]: the UTC time to the second and six random characters. */
internal fun runId(now: Instant): String {
    val time = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(now)
    val random = (1..RUN_ID_CHARS).map { RUN_ID_ALPHABET.random() }.joinToString("")
    return "$time-$random"
}

/** How a live batch ended ([end]) and where its run directory is ([runDir]). */
internal data class LiveReport(
    val runDir: Path,
    val end: LiveEnd,
)

/** [load] of the checkout's files; files that do not load, or cannot be read, are a [HarnessException]. */
private fun <T> loaded(load: () -> T): T =
    try {
        load()
    } catch (invalid: InvalidEvalFilesException) {
        // The checkout's tasks or profile do not load: no batch can run them.
        throw HarnessException(invalid.problems.joinToString("\n") { it.message.orEmpty() }, invalid)
    } catch (unreadable: IOException) {
        // TaskLoader lists and reads the tasks directory itself.
        throw HarnessException("cannot read the tasks: ${unreadable.message}", unreadable)
    } catch (noRules: IllegalArgumentException) {
        // The policy rules hold no rule ids: no refusal could be told expected from unknown.
        throw HarnessException("${noRules.message}", noRules)
    }

/** The blobs of no session, for the model the build check assembles and never calls: each is missing. */
internal val NO_BLOBS: BlobSource = BlobSource { ref -> throw FileNotFoundException("no blob $ref before any run") }

/** The blobs of the session [files] is, for its model. */
internal fun blobs(files: SessionFiles): BlobSource =
    BlobSource { ref -> files.blobs.get(ref) ?: throw FileNotFoundException("no blob $ref in ${files.dir}") }

/**
 * The check that the phone behind [client] is this checkout's build, its tools those this checkout
 * assembles with [model], the gateway's model, which it never calls.
 */
private fun sameBuild(
    client: McpClient,
    model: ChatModel,
): BuildCheck =
    BuildCheck {
        checkSameBuild(assemble(model, PRODUCT).registry.tools, client.discover(), client.tools())
    }

/** The SHA-256 of [file] in lower-case hex. */
private fun sha256(file: Path): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

/** The app's own names, as the product's policy knows them. */
private val PRODUCT = ProductConfig(setOf("dev.phoneagent"), setOf("PhoneAgent"))

private const val PROVIDER = "eval-gateway"
private val ADB_TIMEOUT = Duration.ofMinutes(2)
private const val POLL_MS = 1_000L
private const val TASK_WAIT_MS = 5_000L
private const val RUN_ID_CHARS = 6
private val RUN_ID_ALPHABET = ('a'..'z') + ('0'..'9')

/** The gateway's one [key], handed out for every request: a key store, so a refusal changes nothing. */
internal class GatewayKey(
    private val key: Secret,
) : CredentialResolver {
    override suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue = SecretValue(key.reveal())

    override suspend fun refused(
        credential: Credential,
        value: SecretValue,
    ) = Unit
}
