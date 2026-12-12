package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.BatchPorts
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.Originals
import dev.phoneagent.eval.device.TaskDevice
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.deviceFailure
import dev.phoneagent.eval.device.propertyValue
import dev.phoneagent.eval.device.text
import dev.phoneagent.eval.device.trackedSettings
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import java.nio.file.Path

/**
 * A live batch on one device from start to end, around [LiveBatch]:
 *
 * 1. the device is checked against its profile before anything on it changes, and the APK installed;
 * 2. the tool server's port is read from the phone, and what the preparation changes is read;
 * 3. the device is prepared, with the [gateway]'s port ([LiveConfig.baseUrl]) and [web]'s
 *    reversed and the tool server's forwarded;
 * 4. with a mode B run planned, the phone's model is set ([PhoneModelConfig]), counted as
 *    [TEST_AND_SAVE_REQUESTS] of the gateway's budget spent before it starts; a budget without that
 *    many left, or no gateway, stops the batch here;
 * 5. the tool server is started and paired with the batch's token; then the device goes home (the
 *    start may open this app's page) and the server, still serving there, must listen on the port
 *    forwarded;
 * 6. the tracked settings are read as the baseline the runs are reset to;
 * 7. the runs ([LiveBatch]);
 * 8. once step 3 has begun, however the batch ended, the tool server is stopped and the device
 *    torn down ([BatchDevice.tearDown]).
 *
 * A step before the runs that fails ([deviceFailure]) stops the batch: no run is run. A batch
 * without a [gateway] sends no model request ([ProbeRunner]).
 *
 * @param nonce the id of the phone's model request.
 */
internal class LiveRun(
    private val phone: LivePhone,
    private val gateway: BatchGateway?,
    private val writer: RunWriter,
    private val web: FakeWebServer,
    private val nonce: () -> String,
) {
    private val adb = phone.adb
    private val device = phone.device
    private val server = phone.server

    /**
     * Runs [plan] after installing [apk] and pairing the tool server with the token [digest], each
     * run by its mode's runner of those [runners] makes for the tool server's port, with its slot check.
     */
    suspend fun run(
        apk: Path,
        digest: String,
        plan: List<PlannedRun>,
        runners: (Int) -> BatchRunners,
    ): LiveEnd {
        var checked: Pair<Int, Originals>? = null
        val unchecked = deviceFailure { checked = checked(apk) }
        val (forwarded, originals) =
            checked ?: return LiveEnd(notRun(plan, "the device could not be checked: $unchecked"), emptyList(), null)
        val reversed = listOfNotNull(gateway?.config?.baseUrl?.port) + web.address.port
        val ports = BatchPorts(reversed, forwarded)
        var baseline: Map<SettingKey, String?> = emptyMap()
        var fingerprint: String? = null
        val unprepared =
            deviceFailure {
                device.prepare(ports)
                if (plan.any { it.mode == RunMode.B }) {
                    configureModel(gateway ?: throw DeviceStateException("a mode B run needs the model gateway"))
                }
                server.start(digest)
                device.goHome()
                val listening = server.awaitServing()
                if (listening != forwarded) {
                    throw DeviceStateException("the tool server listens on $listening, not on $forwarded as forwarded")
                }
                fingerprint = propertyValue(adb.text(Getprop(FINGERPRINT)))
                baseline = trackedSettings(adb)
            }
        var left: List<String> = emptyList()
        val end =
            try {
                if (unprepared != null) {
                    notRun(plan, "the batch could not be set up: $unprepared")
                } else {
                    val batch = LiveBatch(device, phone.taskDevice, writer, web, gateway?.budget, baseline)
                    val phoneSide = runners(forwarded)
                    batch.run(plan, phoneSide.modes, phoneSide.slot)
                }
            } finally {
                left = server.stop() + device.tearDown(ports, originals)
                left.forEach { writer.log("teardown: $it") }
            }
        return LiveEnd(end, left, fingerprint)
    }

    /**
     * Checks the device and installs [apk]; the tool server's port and what the preparation will
     * change, as they are before it.
     */
    private fun checked(apk: Path): Pair<Int, Originals> {
        device.checkProfile()
        device.install(apk)
        val port = server.status().port ?: throw DeviceStateException("the tool server's port cannot be read")
        return port to device.originals()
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
 * What a batch's runs use on the phone's tool server: each mode's runner ([modes]) and the check that
 * the phone's task slot is free before each run ([slot]).
 */
internal class BatchRunners(
    val modes: Map<RunMode, ModeRunner>,
    val slot: TaskSlot,
)

/** The model gateway of a batch's runs ([config]), and the requests they may send to it ([budget]). */
internal class BatchGateway(
    val config: LiveConfig,
    val budget: RequestBudget,
)

/**
 * The phone as a live batch drives it over [adb]: the batch's side of the device ([device]), the
 * tool server, the model config of mode B, and the device side of each task ([taskDevice]).
 */
internal class LivePhone(
    val adb: Adb,
    val device: BatchDevice,
    val server: ToolServer,
    val model: PhoneModelConfig,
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

/** A batch that stopped for [stop] before its first run: none of [plan] ran. */
private fun notRun(
    plan: List<PlannedRun>,
    stop: String,
) = BatchEnd(emptyList(), plan, stop)

private const val FINGERPRINT = "ro.build.fingerprint"
