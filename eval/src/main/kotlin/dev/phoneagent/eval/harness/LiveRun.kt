package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.BatchPorts
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.GatedAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.JvmShutdownHooks
import dev.phoneagent.eval.device.Mappings
import dev.phoneagent.eval.device.Originals
import dev.phoneagent.eval.device.PortMapping
import dev.phoneagent.eval.device.Prepared
import dev.phoneagent.eval.device.ShutdownHooks
import dev.phoneagent.eval.device.TaskDevice
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.deviceFailure
import dev.phoneagent.eval.device.oneLine
import dev.phoneagent.eval.device.propertyValue
import dev.phoneagent.eval.device.restoreLeft
import dev.phoneagent.eval.device.text
import dev.phoneagent.eval.device.trackedSettings
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.remote.BuildMismatchException
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * A live batch on one device from start to end, around [LiveBatch]:
 *
 * 1. what the last batch on the device changed and did not put back ([journal]) is put back
 *    ([restoreLeft]), the port mappings it made removed where they are still as it made them, or
 *    the device is refused; the device is checked against its profile before
 *    anything on it changes, and the APK installed and checked to be the one the device holds;
 * 2. the tool server's port is read from the phone, and what the preparation changes is read and
 *    kept in [journal] before any of it changes;
 * 3. the device is prepared, with the [gateway]'s port ([LiveConfig.baseUrl]) and [web]'s
 *    reversed and the tool server's forwarded, each mapping kept in [journal] before it is made, and
 *    taken out again when its command failed (an exit code); one whose result is not known stays
 *    kept, and the teardown removes it only where it is listed as made;
 * 4. the tool server is started and paired with the batch's token; then the device goes home (the
 *    start may open this app's page) and the server, still serving there, must listen on the port
 *    forwarded;
 * 5. the tracked settings are read as the baseline the runs are reset to, and kept in [journal]
 *    with what step 2 read before the first run changes them;
 * 6. the phone must be this checkout's build ([BatchRunners.build]), whatever modes the batch runs;
 * 7. with a mode B run planned, the phone's model is set ([PhoneModelConfig]), counted as
 *    [TEST_AND_SAVE_REQUESTS] of the gateway's budget spent before it starts; a budget without that
 *    many left, or no gateway, stops the batch here;
 * 8. the runs ([LiveBatch]);
 * 9. once step 3 has begun, however the batch ended (a failure of any kind, in the preparation
 *    too), what it changed is undone: the tool server stopped once its start began, and the device
 *    torn down ([BatchDevice.tearDown]) as far as the preparation got ([Prepared]); a failure that
 *    is not a device step's, a cancellation too, is thrown as it was, once the teardown ran and
 *    logged its problems, with what the teardown threw attached to it. A
 *    teardown with no problem, after runs each of whose resets put the device back ([Resets]),
 *    drops what [journal] kept; otherwise it is left for the next batch on the device to put back,
 *    and each reset that did not is a problem of the teardown too. The lines the harness log
 *    could not take, the adb lines ([LivePhone.unlogged]) and the teardown's problems, are a
 *    problem of the teardown, reported last once it ran: a log that fails keeps none from the end.
 *    From step 3 the teardown is also a shutdown hook ([hooks]): a JVM that exits before the batch
 *    ends (an interrupt) tears the device down with adb, once ([OnceTeardown]); a teardown the
 *    batch began is waited for, and what [journal] kept stays for the next batch to check. Either
 *    way the teardown first closes the phone's adb ([GatedAdb.close]): from then on no step of the
 *    preparation or the runs reaches the device, and the teardown waits, within
 *    [BatchGuards.teardownDeadline], for the command in flight to end; one that does not is a
 *    problem of the teardown, the hook's too when the batch gets to report it. The hook waits for
 *    the command and then for the teardown within that one deadline, so the JVM exits within it:
 *    for the command at most half of it, so that a command that outlasts the deadline still leaves
 *    the teardown the rest, running beside it. A teardown that does not end in time is left to the
 *    next batch, by what [journal] kept.
 *
 * A step before the runs that fails ([deviceFailure], or a phone of another build) stops the batch:
 * no run is run, and the gateway has had no request. A batch without a [gateway] sends no model
 * request ([ProbeRunner]).
 *
 * @param guards what keeps the batch's changes from outliving it.
 * @param nonce the id of the phone's model request.
 */
internal class LiveRun(
    private val phone: LivePhone,
    private val gateway: BatchGateway?,
    private val writer: RunWriter,
    private val web: FakeWebServer,
    guards: BatchGuards,
    private val nonce: () -> String,
) {
    private val journal = guards.journal
    private val hooks = guards.hooks
    private val deadline = guards.teardownDeadline
    private val adb = phone.adb
    private val device = phone.device
    private val server = phone.server

    /**
     * Runs [plan] after installing [apk], whose SHA-256 is [apkSha256], and pairing the tool server
     * with the token [digest], each run by its mode's runner of those [runners] makes for the tool
     * server's port, with its slot check. The batch holds the device's lock ([BatchJournal.lock])
     * from before it reads what the last batch left until its teardown dropped or left the journal;
     * while another batch holds it, nothing reaches the device and no run runs.
     */
    suspend fun run(
        apk: Path,
        apkSha256: String,
        digest: String,
        plan: List<PlannedRun>,
        runners: (Int) -> BatchRunners,
    ): LiveEnd {
        val lock =
            journal.lock()
                ?: return writer.redacted(
                    LiveEnd(
                        notRun(plan, "another batch is running on this device: it holds ${journal.lockFile}"),
                        emptyList(),
                        null,
                    ),
                )
        return lock.use { locked(apk, apkSha256, digest, plan, runners) }
    }

    /** [run] with the device's lock held. */
    private suspend fun locked(
        apk: Path,
        apkSha256: String,
        digest: String,
        plan: List<PlannedRun>,
        runners: (Int) -> BatchRunners,
    ): LiveEnd {
        var checked: Pair<Int, Originals>? = null
        val unchecked = deviceFailure { checked = checked(apk, apkSha256) }
        val (forwarded, originals) =
            checked
                ?: return writer.redacted(
                    LiveEnd(notRun(plan, "the device could not be checked: $unchecked"), emptyList(), null),
                )
        val reversed = listOfNotNull(gateway?.config?.baseUrl?.port) + web.address.port
        val ports = BatchPorts(reversed, forwarded)
        val kept = Changes(originals.values)
        journal.keep(kept.settings)
        val prepared = Prepared(journal.serial)
        val serverStarted = AtomicBoolean(false)
        val teardown =
            OnceTeardown {
                adb.tearingDown {
                    (if (serverStarted.get()) server.stop() else emptyList()) + device.tearDown(prepared, originals)
                }
            }
        val hookClosed = AtomicBoolean(true)
        val hook =
            hooks.add {
                val began = System.nanoTime()
                hookClosed.set(adb.close(deadline.dividedBy(HOOK_CLOSE_SHARE)))
                teardown.onShutdown(maxOf(Duration.ZERO, deadline.minusNanos(System.nanoTime() - began)))
            }
        var started: Started? = null
        var left: List<String> = emptyList()
        var resets: Resets? = null
        var failed: Throwable? = null

        @Suppress("SuspendFunSwallowedCancellation") // Rethrown as it is: only noted for the teardown to attach to.
        val end =
            try {
                val unprepared =
                    deviceFailure {
                        device.prepare(ports, prepared, kept.keptIn(journal))
                        serverStarted.set(true)
                        started = started(digest, forwarded)
                    }
                started?.let {
                    kept.settings = it.baseline + originals.values
                    journal.keep(kept.settings, kept.mappings)
                    ready(plan, runners(forwarded), Resets(it.baseline).also { made -> resets = made })
                }
                    ?: notRun(plan, "the batch could not be set up: $unprepared")
            } catch (cancelled: CancellationException) {
                throw cancelled.also { failed = it }
            } catch (
                @Suppress("TooGenericExceptionCaught") thrown: Throwable, // Kept to carry what the teardown throws.
            ) {
                failed = thrown
                throw thrown
            } finally {
                left = tornDownAfter(failed) { tornDown(teardown, hook, hookClosed, resets?.left.orEmpty()) }
            }
        return writer.redacted(LiveEnd(end, left, started?.fingerprint))
    }

    /**
     * Runs [teardown] unless the shutdown hook claimed it, then unregisters [hook]; drops what
     * [journal] kept when the teardown had no problem and no run's reset left anything ([unreset]);
     * logs the problems, and returns them with, last, the lines the harness log missed: the adb
     * lines ([LivePhone.unlogged]) and these problems' own, which the log not taking them does not
     * keep from being returned.
     */
    private fun tornDown(
        teardown: OnceTeardown,
        hook: AutoCloseable,
        hookClosed: AtomicBoolean,
        unreset: List<String>,
    ): List<String> {
        val closed = adb.close(deadline) && hookClosed.get()
        val ran =
            try {
                teardown.run()
            } finally {
                hook.close()
            }
        val left = listOfNotNull(STILL_RUNNING.takeUnless { closed }) + (ran ?: listOf(BY_THE_HOOK)) + unreset
        if (left.isEmpty()) journal.drop()
        val missed = writer.logEach(left.map { "teardown: $it" })
        val adbMissed = phone.unlogged()
        val unlogged =
            when {
                missed == null -> adbMissed
                adbMissed == null -> "the harness log missed $missed"
                else -> "$adbMissed; and $missed"
            }
        return left + listOfNotNull(unlogged)
    }

    /**
     * Checks the device and installs [apk], checked to be what the device holds by [sha256]; the tool
     * server's port and what the preparation will change, as they are before it.
     */
    private fun checked(
        apk: Path,
        sha256: String,
    ): Pair<Int, Originals> {
        putBackLeft()
        device.checkProfile()
        device.install(apk, sha256)
        val port = server.status().port ?: throw DeviceStateException("the tool server's port cannot be read")
        return port to device.originals()
    }

    /**
     * Puts back what the last batch on this device changed and did not put back, as [journal] kept
     * it; a device that is not all put back is refused, the journal kept for the next try, and the
     * refusal names its file and the ways out: put back by hand what is left, or delete the file.
     */
    private fun putBackLeft() {
        val left = journal.left() ?: return
        val problems = restoreLeft(adb, device, Originals(left.settings), left.mappings, journal.serial)
        if (problems.isNotEmpty()) {
            throw DeviceStateException(
                "the last batch on this device was not torn down, and putting back what it changed left: " +
                    problems.joinToString("; ") + "; it stays kept in ${journal.file} for the next batch: " +
                    "put back by hand what is left (remove a port mapping listed otherwise, if it is not " +
                    "another tool's), or delete that file once the device is known to be as it was",
            )
        }
        journal.drop()
        writer.log("put back what the last batch on this device changed and did not tear down")
    }

    /**
     * Starts the tool server with [digest], goes home, and checks it still serves on [forwarded];
     * then reads the device's fingerprint and the tracked settings.
     */
    private fun started(
        digest: String,
        forwarded: Int,
    ): Started {
        server.start(digest)
        device.goHome()
        val listening = server.awaitServing()
        if (listening != forwarded) {
            throw DeviceStateException("the tool server listens on $listening, not on $forwarded as forwarded")
        }
        return Started(propertyValue(adb.text(Getprop(FINGERPRINT))), trackedSettings(adb))
    }

    /**
     * Runs [plan] with [phoneSide] once the phone is this checkout's build and, for a mode B run, its
     * model is set; the runs reset as [resets] says.
     */
    private suspend fun ready(
        plan: List<PlannedRun>,
        phoneSide: BatchRunners,
        resets: Resets,
    ): BatchEnd {
        val differs = differentBuild(phoneSide.build)
        val unset =
            if (differs != null || plan.none { it.mode == RunMode.B }) {
                null
            } else {
                deviceFailure {
                    configureModel(gateway ?: throw DeviceStateException("a mode B run needs the model gateway"))
                }
            }
        return when {
            differs != null -> {
                notRun(plan, "the phone is not this checkout's build: $differs")
            }

            unset != null -> {
                notRun(plan, "the batch could not be set up: $unset")
            }

            else -> {
                LiveBatch(device, phone.taskDevice, writer, web, gateway?.budget, resets)
                    .run(plan, phoneSide.modes, phoneSide.slot)
            }
        }
    }

/** Sets the phone's model to [gateway]'s, counting its test and save as spent first. */
    private fun configureModel(gateway: BatchGateway) {
        val budget = gateway.budget
        if (budget.left < TEST_AND_SAVE_REQUESTS) {
            throw DeviceStateException(
                "the batch's request budget (${budget.left} left) does not cover the phone's test and save " +
                    "($TEST_AND_SAVE_REQUESTS)",
            )
        }
        budget.spend(TEST_AND_SAVE_REQUESTS)
        phone.model.configure(gateway.config, nonce())
    }
}

/**
 * What a batch's runs use on the phone's tool server: each mode's runner ([modes]), the check that the
 * phone is this checkout's build, once before the batch's first run ([build]), and the check that the
 * phone's task slot is free before each run ([slot]).
 */
internal class BatchRunners(
    val modes: Map<RunMode, ModeRunner>,
    val build: BuildCheck,
    val slot: TaskSlot,
)

/** Checks the phone is this checkout's build. */
internal fun interface BuildCheck {
    /** Throws [BuildMismatchException] when it is not, an [IOException] when the phone does not answer. */
    suspend fun check()
}

/**
 * Why the phone is not this checkout's build by [check], or `null` when it is; a tool server that does
 * not answer counts as not, since nothing then shows it is.
 */
private suspend fun differentBuild(check: BuildCheck): String? =
    try {
        check.check()
        null
    } catch (mismatch: BuildMismatchException) {
        // The phone answered with other tools or instructions.
        oneLine(mismatch.message.orEmpty())
    } catch (failed: IOException) {
        // The phone's tool server gave no answer to compare.
        oneLine("the phone's tool server failed: ${failed.message}")
    }

/**
 * What a batch keeps in its journal, as it goes: the [settings] as it found them, and the port
 * [mappings] it made, each before it changes it.
 */
private class Changes(
    var settings: Map<SettingKey, String?>,
) {
    val mappings: MutableList<PortMapping> = CopyOnWriteArrayList()

    /**
     * The mappings a preparation makes, each kept in [journal] before it is made, and taken out of it
     * again when its command failed: the next batch then leaves alone one like it, which is not this
     * batch's.
     */
    fun keptIn(journal: BatchJournal): Mappings =
        object : Mappings {
            override fun making(mapping: PortMapping) {
                mappings += mapping
                journal.keep(settings, mappings)
            }

            override fun unmade(mapping: PortMapping) {
                mappings -= mapping
                journal.keep(settings, mappings)
            }
        }
}

/** What starting the tool server read: the device's build [fingerprint], and the tracked settings' [baseline]. */
private class Started(
    val fingerprint: String?,
    val baseline: Map<SettingKey, String?>,
)

/**
 * What keeps a batch's changes on the device from outliving it: where they are kept until its
 * teardown put them back ([journal]), where the teardown is registered to run when the JVM shuts
 * down ([hooks]), and how long the teardown waits for the command in flight, and the shutdown hook
 * for that and its teardown together ([teardownDeadline]).
 */
internal class BatchGuards(
    val journal: BatchJournal,
    val hooks: ShutdownHooks = JvmShutdownHooks,
    val teardownDeadline: Duration = SHUTDOWN_TEARDOWN,
)

/** The model gateway of a batch's runs ([config]), and the requests they may send to it ([budget]). */
internal class BatchGateway(
    val config: LiveConfig,
    val budget: RequestBudget,
)

/**
 * The phone as a live batch drives it over [adb], which its teardown closes: the batch's side of the
 * device ([device]), the tool server, the model config of mode B, and the device side of each task
 * ([taskDevice]), each over [adb] too; what the harness log missed of [adb]'s commands
 * ([LoggedAdb.unlogged]), `null` when nothing.
 */
internal class LivePhone(
    val adb: GatedAdb,
    val device: BatchDevice,
    val server: ToolServer,
    val model: PhoneModelConfig,
    val unlogged: () -> String? = { null },
    val taskDevice: (Task) -> TaskDevice,
)

/**
 * How a live batch ended: its runs ([batch]), the problems its teardown left (each also in the
 * harness's log), and the device's build fingerprint, `null` when it was not read.
 */
internal data class LiveEnd(
    val batch: BatchEnd,
    val teardown: List<String>,
    val fingerprint: String?,
)

/**
 * [end] with its stop and teardown problems redacted as the run directory's files are: they hold
 * what adb printed, and are printed to the terminal.
 */
private fun RunWriter.redacted(end: LiveEnd): LiveEnd =
    end.copy(
        batch = end.batch.copy(stop = end.batch.stop?.let(redaction::redact)),
        teardown = end.teardown.map(redaction::redact),
    )

/**
 * What [teardown] returns; with [failure] on its way, what [teardown] throws is attached to it
 * instead ([Throwable.addSuppressed]), so the failure goes on as it was, with nothing returned.
 */
private inline fun tornDownAfter(
    failure: Throwable?,
    teardown: () -> List<String>,
): List<String> {
    if (failure == null) return teardown()
    return try {
        teardown()
    } catch (
        @Suppress("TooGenericExceptionCaught") second: Throwable, // The first failure is the batch's.
    ) {
        failure.addSuppressed(second)
        emptyList()
    }
}

/**
 * Writes each of [lines] to the harness log; a line it cannot take is counted, not thrown. How many
 * it missed and why the first, or `null` when it took them all.
 */
private fun RunWriter.logEach(lines: List<String>): String? {
    var missed = 0
    var first: String? = null
    for (line in lines) {
        try {
            log(line)
        } catch (missedLine: HarnessException) {
            // The teardown's problems are returned all the same, this failure with them.
            if (missed++ == 0) first = oneLine(missedLine.message.orEmpty())
        }
    }
    return first?.let { "$missed teardown lines, the first as $it" }
}

/** A batch that stopped for [stop] before its first run: none of [plan] ran. */
private fun notRun(
    plan: List<PlannedRun>,
    stop: String,
) = BatchEnd(emptyList(), plan, stop)

private const val FINGERPRINT = "ro.build.fingerprint"

/** What the batch says when a device step was still running once its teardown waited all it could. */
private const val STILL_RUNNING = "a device step was still running when the teardown began, which ran beside it"

/** What the batch says of a teardown the shutdown hook claimed, whose problems it does not see. */
private const val BY_THE_HOOK = "the JVM's shutdown hook ran the teardown, whose problems are not known here"

/** The share of the hook's deadline, as its divisor, it waits at most for the command in flight. */
private const val HOOK_CLOSE_SHARE = 2L

/** How long the shutdown hook waits for the command in flight and the teardown before the JVM exits anyway. */
private val SHUTDOWN_TEARDOWN = Duration.ofSeconds(30)
