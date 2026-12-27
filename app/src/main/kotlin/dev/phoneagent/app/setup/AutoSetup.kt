package dev.phoneagent.app.setup

import android.Manifest
import android.util.Log
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Where the grant of WRITE_SECURE_SETTINGS stands for one helper. */
internal enum class GrantStage {
    /** Asked; the helper has not answered yet. */
    GRANTING,

    /** The helper granted it, and read it back. */
    GRANTED,

    /** The helper could not grant it, or not confirm it (a ROM that blocks `pm grant`). */
    FAILED,

    /** The helper may not grant it: our own bug, as it is the one permission it may. */
    NOT_ALLOWED,

    /** No answer: the helper went away, or threw. */
    NO_ANSWER,
}

/** The grant asked of the helper [pid]. */
internal data class GrantMark(
    val pid: Int,
    val stage: GrantStage,
)

/** Where turning our accessibility service on stands (design §4.1). */
internal enum class SwitchStage {
    /** Writing the settings, or waiting for the system to bind the service. */
    SWITCHING,

    /** The system bound the service. */
    CONNECTED,

    /** The settings hold, but the system did not bind the service in time. */
    NOT_BOUND,

    /** The read back did not have what was written ([SwitchResult.NOT_KEPT]). */
    NOT_KEPT,

    /**
     * The system refused the write ([SwitchResult.REFUSED]): the app may not write secure settings.
     * The helper connected then is asked to grant the permission again, once per helper
     * ([AutoSetupState.regranted]); while it answers, [AutoSetupState.grant] is under way.
     */
    REFUSED,
}

/** Where repairing our accessibility service stands (design §4.3; [RepairResult]). */
internal enum class RepairStage {
    /** Taking it out, putting it back, waiting for the system to bind it. */
    REPAIRING,

    /** The system bound it again. */
    REPAIRED,

    /** Not bound after every try. */
    STUCK,

    /** Ours was taken out meanwhile, and is left out. */
    LEFT_OUT,

    /** A write was refused. */
    REFUSED,

    /**
     * Not started: the repairs of the last while were spent ([RepairBudget]), as the service
     * stopped again after each.
     */
    KEEPS_STOPPING,
}

/**
 * The automatic steps as they stand (design §2.5): whether the user [agreed] to them, the [grant]
 * asked of the last helper, the last turning on of [accessibility], the pid of the helper that
 * was asked to grant the permission again after a refused write ([regranted]), and the last
 * [repair]; `null` before any. [stopUnsaved] once the user took the agreement back and that did not
 * reach the disk: it holds in this process, and the next one may go on as before.
 */
internal data class AutoSetupState(
    val agreed: Boolean,
    val grant: GrantMark? = null,
    val accessibility: SwitchStage? = null,
    val regranted: Int? = null,
    val repair: RepairStage? = null,
    val stopUnsaved: Boolean = false,
)

/** What the setup screens ask of the automatic steps ([AutoSetup.actions] in the app); each returns at once. */
internal interface AutoSetupActions {
    /** The user agreed to them ([SetupAction.START_AUTO_SETUP]). */
    fun agree()

    /** The user turns accessibility on again ([SetupAction.REOPEN_ACCESSIBILITY]). */
    fun reopen()

    /** The user probes again ([SetupAction.REPROBE]). */
    fun reprobe()

    /** The user takes the agreement back ([SetupAction.STOP_AUTO_SETUP]). */
    fun withdraw()
}

/** Whether the user agreed to the automatic steps; kept across processes. */
internal interface AgreementNote {
    fun read(): Boolean

    /**
     * The user agreed, or for `false` took that back, which is kept once this returns; the result is
     * `false` when it did not reach the disk, so that only this process has it. That they agreed is
     * kept later, and not known here.
     */
    fun write(agreed: Boolean): Boolean
}

/** The helper's launches by themselves, as the automatic steps' user stops them and lets them go on. */
internal interface AutoLaunches {
    /**
     * Launches none any more, in later processes either: notes that, calls [noted] with whether the
     * note reached the disk, then ends those under way, which may take a while.
     */
    suspend fun stop(noted: (saved: Boolean) -> Unit)

    /** Lets them go on. */
    fun resume()
}

/**
 * The automatic steps the user agreed to (design §2.3 steps 5 and 6); none before they agreed.
 * - The grant: each helper that connects is asked once to grant this app WRITE_SECURE_SETTINGS,
 *   unless the app [held] it already. Asked when [start]ed, when the helper connects and when the
 *   user [agree]s. A helper is told by its pid, which only memory keeps: a new process asks again,
 *   and a helper whose grant failed is not asked again until [reprobe].
 * - Accessibility: [switch] turns our service on when a grant was just granted, and when the user
 *   agrees or [reopen]s with the permission held; then the system has [connectTimeoutMs] to bind
 *   it, as [service] tells. A write the system refuses has the helper connected then asked for the
 *   permission again, once per helper: granted, it is turned on once more. [reprobe] turns it on
 *   again only after a write of this process failed (not kept, or refused). Never at any other
 *   time: once the permission is held, a service that is off was turned off by the user (design
 *   §4.2), and stays so.
 * - The repair (design §4.3): a service that is listed but not bound is [repair]ed, once the user
 *   agreed, with the permission held and the user [unlocked]: when turning it on found it not
 *   bound in time, and when the watch of the settings says so ([repairStuck], [StuckWatch]). One
 *   at a time, and neither a repair nor turning on while the other is under way; after one got
 *   stuck or was refused, none again until the system binds the service. Each one takes from
 *   [budget], kept across processes: once that is spent, the service keeps stopping and none is
 *   started ([RepairStage.KEEPS_STOPPING]) until the budget allows again.
 * - The background screens: [reprobe] has them probed again too ([probeScreens]), also before the
 *   user agreed, as a probe writes nothing.
 * - The helper's automatic launches: these are not the agreement's, as a helper is launched once
 *   paired, agreed or not. But the user who [withdraw]s wants none of it any more: [launches] stop
 *   then, and go on as the user agrees again.
 *
 * Once the user withdrew, nothing more is asked, written or repaired, in this process whatever the
 * disk took of it ([AutoSetupState.stopUnsaved]); withdrawing again tries to keep it once more. A
 * repair under way ends as it would have, so ours is not left out of the list by it. What was
 * granted and turned on stays: the app cannot give the permission back, and accessibility on was
 * the user's choice.
 *
 * Each runs in [scope], which must allow blocking: the grant is a Binder call, as are [held] and
 * [grantOf]'s, [switch] reads and writes the settings, and [budget] the disk. Each returns that
 * work, which ends once it was done, or there was nothing to do. [state]'s first read reads [note].
 */
@Suppress("LongParameterList") // The feeds the coordinator wires, one each.
internal class AutoSetup(
    private val note: AgreementNote,
    private val helper: Lazy<HelperLauncher.Helper>,
    private val held: () -> Boolean,
    private val grantOf: (HelperState.Connected) -> SelfGrant,
    private val switch: () -> SwitchResult,
    private val repair: suspend () -> RepairResult,
    private val unlocked: () -> Boolean,
    private val budget: RepairBudget,
    private val probeScreens: () -> Unit,
    private val launches: AutoLaunches,
    private val service: StateFlow<Any?>,
    private val connectTimeoutMs: Long,
    private val scope: CoroutineScope,
) {
    /**
     * Each write sets only the fields of the step that writes, also under [lock]: a step that decided
     * on a read writes none of the rest of it back, so what another wrote meanwhile stays, such as
     * the bind clearing a repair that gave up.
     */
    private val current: MutableStateFlow<AutoSetupState> by lazy { MutableStateFlow(AutoSetupState(note.read())) }

    /** Guards each step's decision on [state], from its read to its write: one grant asked, one list write at once. */
    private val lock = Any()

    /** One [agree] or [withdraw] at a time, so the launches end up as the user last said. */
    private val agreeing = Mutex()

    /** Where the automatic steps stand. */
    val state: StateFlow<AutoSetupState> get() = current

    /** What the screens ask of these steps. */
    val actions: AutoSetupActions =
        object : AutoSetupActions {
            override fun agree() {
                this@AutoSetup.agree()
            }

            override fun reopen() {
                this@AutoSetup.reopen()
            }

            override fun reprobe() {
                this@AutoSetup.reprobe()
            }

            override fun withdraw() {
                this@AutoSetup.withdraw()
            }
        }

    /**
     * Watches the helper from now on, and asks the one connected now; and the service: once it is
     * bound, a repair that got stuck or was refused may be tried again.
     */
    fun start(): Job =
        scope.launch {
            // Only what is current when it runs: a change delivered late asks no helper that went away.
            helper.value.addListener { scope.launch { ask() } }
            scope.launch {
                service.collect { bound ->
                    if (bound != null) current.update { if (it.repair in GAVE_UP) it.copy(repair = null) else it }
                }
            }
            ask()
        }

    /**
     * The user agreed: from now on, and for the helper connected now; with the permission held,
     * accessibility is turned on at once.
     */
    fun agree(): Job =
        scope.launch {
            agreeing.withLock {
                note.write(true)
                current.update { it.copy(agreed = true, stopUnsaved = false) }
                launches.resume()
            }
            if (held()) switchOn() else ask()
        }

    /**
     * The user takes the agreement back: nothing is done for them from now on (see the class). That
     * the launches stop is kept first: a process that dies before the agreement is taken back on the
     * disk too leaves no launch, and the setup page offers to start again.
     */
    fun withdraw(): Job =
        scope.launch {
            agreeing.withLock {
                current.update { it.copy(agreed = false) }
                launches.stop { launchesSaved ->
                    val saved = note.write(false) && launchesSaved
                    if (!saved) Log.w(TAG, "that the user stopped the automatic steps was not saved")
                    current.update { it.copy(stopUnsaved = !saved) }
                }
            }
        }

    /**
     * The user turns accessibility on again (design §4.2): that is their agreement too, so as
     * [agree].
     */
    fun reopen(): Job = agree()

    /**
     * The user probes again: has the background screens probed again ([probeScreens]); asks the
     * helper connected now again, also one that was asked already (one that is still answering is
     * not asked a second time); then, after a write of this process that failed, turns
     * accessibility on again. A service that is off with no such failure was turned off by the
     * user: only [reopen] turns it on.
     */
    fun reprobe(): Job =
        scope.launch {
            probeScreens()
            synchronized(lock) {
                current.update { now -> if (now.grant?.stage == GrantStage.GRANTING) now else now.copy(grant = null) }
            }
            ask()
            if (current.value.accessibility in FAILED_WRITES) switchOn()
        }

    /**
     * Our service is listed, and the system has not bound it: repairs it (design §4.3), unless the
     * service is bound by the time the repair would start (read again after the permission and the
     * unlock are checked, before the budget is spent), the user did not agree, the app does not
     * hold the permission, the user has not unlocked the phone, it is being turned on or repaired
     * already, or a repair of this process got stuck, was refused or found the [budget] spent since
     * it was last bound. With the budget spent, it is [RepairStage.KEEPS_STOPPING] instead. A bind
     * clears a repair that gave up, and the spent budget's stage: one seen after the stage is
     * written, the watch of the service ([start]) clears; one seen before, since the service was
     * read here, this clears once it wrote the stage.
     */
    fun repairStuck(): Job =
        scope.launch {
            synchronized(lock) {
                val now = current.value
                // Bound by now, as after turning on gave up waiting for it: nothing to repair.
                val due = now.agreed && !now.busy && now.repair !in GAVE_UP && service.value == null
                if (!due || !held() || !unlocked()) return@launch
                // Read again after those Binder calls, which may take long, and before the budget is spent.
                if (service.value != null) return@launch
                if (!budget.take()) {
                    current.update { it.copy(repair = RepairStage.KEEPS_STOPPING) }
                    if (service.value != null) {
                        current.update { if (it.repair == RepairStage.KEEPS_STOPPING) it.copy(repair = null) else it }
                    }
                    return@launch
                }
                current.update { it.copy(repair = RepairStage.REPAIRING) }
            }
            // Also when repairing failed otherwise: nothing stays under way for good.
            var stage = RepairStage.STUCK
            try {
                stage = repairStage(repair())
            } finally {
                current.update { it.copy(repair = stage) }
                if (stage in GAVE_UP && service.value != null) {
                    current.update { if (it.repair == stage) it.copy(repair = null) else it }
                }
            }
        }

    private suspend fun ask() {
        val connected = helper.value.state as? HelperState.Connected ?: return
        val asked =
            synchronized(lock) {
                val now = current.value
                if (!now.agreed || now.grant?.pid == connected.pid || held()) return
                GrantMark(connected.pid, GrantStage.GRANTING).also { mark -> current.update { it.copy(grant = mark) } }
            }
        grant(connected, asked)
    }

    /** Asks [connected] for the permission, as [asked] marks it; granted, accessibility is turned on. */
    private suspend fun grant(
        connected: HelperState.Connected,
        asked: GrantMark,
    ) {
        var stage = GrantStage.NO_ANSWER
        try {
            stage = grantStage(grantOf(connected).grantSelf(Manifest.permission.WRITE_SECURE_SETTINGS))
        } catch (gone: HelperCallException) {
            // Its message may hold what the helper threw: only the class of the cause.
            Log.w(TAG, "helper ${connected.pid} did not answer the grant: ${gone.cause?.javaClass?.name}")
        } finally {
            // Also when the call failed otherwise: nothing stays asked for good.
            synchronized(lock) {
                current.update { if (it.grant === asked) it.copy(grant = GrantMark(asked.pid, stage)) else it }
            }
        }
        if (stage == GrantStage.GRANTED) switchOn()
    }

    /**
     * Turns accessibility on and waits for the service, unless the user did not agree, or it or a
     * repair is under way: a repair writes the same list.
     */
    private suspend fun switchOn() {
        synchronized(lock) {
            val now = current.value
            if (!now.agreed || now.busy || !held()) return
            current.update { it.copy(accessibility = SwitchStage.SWITCHING) }
        }
        // Also when switching failed otherwise: nothing stays under way for good.
        var stage = SwitchStage.NOT_KEPT
        var again: Pair<HelperState.Connected, GrantMark>? = null
        try {
            stage = switched(switch(), service, connectTimeoutMs)
        } finally {
            again = settle(stage)
        }
        again?.let { (connected, asked) -> grant(connected, asked) }
        if (stage == SwitchStage.NOT_BOUND) repairStuck()
    }

    /**
     * Records where switching ended, [stage]. After a refused write, also the grant asked again of
     * the helper connected now, which it returns, unless that helper was asked again already: once
     * per helper (design §8.1), so a ROM that refuses the write whatever is granted is not asked
     * round and round. Nor while that helper is being asked ([ask]): its answer, granted, turns
     * accessibility on again, and a write refused then asks it once more. Nor once the user took the
     * agreement back.
     */
    private fun settle(stage: SwitchStage): Pair<HelperState.Connected, GrantMark>? =
        synchronized(lock) {
            val now = current.value
            val connected =
                (helper.value.state as? HelperState.Connected)?.takeIf {
                    now.agreed && stage == SwitchStage.REFUSED && it.pid != now.regranted && !now.asking(it.pid)
                }
            if (connected == null) {
                current.update { it.copy(accessibility = stage) }
                return null
            }
            val asked = GrantMark(connected.pid, GrantStage.GRANTING)
            current.update { it.copy(accessibility = stage, grant = asked, regranted = connected.pid) }
            connected to asked
        }
}

/**
 * Where turning on stands after a write that came to [result]; when it was written, once [service] is
 * bound or [timeoutMs] is over.
 */
private suspend fun switched(
    result: SwitchResult,
    service: StateFlow<Any?>,
    timeoutMs: Long,
): SwitchStage =
    when (result) {
        SwitchResult.ON -> {
            val bound = withTimeoutOrNull(timeoutMs) { service.first { it != null } }
            if (bound == null) SwitchStage.NOT_BOUND else SwitchStage.CONNECTED
        }

        SwitchResult.NOT_KEPT -> {
            SwitchStage.NOT_KEPT
        }

        SwitchResult.REFUSED -> {
            SwitchStage.REFUSED
        }
    }

/** The grant's stage for the helper's answer [result] ([GrantResult]); one this release does not know failed. */
private fun grantStage(result: Int): GrantStage =
    when (result) {
        GrantResult.GRANTED -> {
            GrantStage.GRANTED
        }

        GrantResult.NOT_ALLOWED -> {
            GrantStage.NOT_ALLOWED
        }

        GrantResult.FAILED -> {
            GrantStage.FAILED
        }

        else -> {
            Log.w(TAG, "the helper answered the grant with $result, which this release does not know")
            GrantStage.FAILED
        }
    }

private fun repairStage(result: RepairResult): RepairStage =
    when (result) {
        RepairResult.REPAIRED -> RepairStage.REPAIRED
        RepairResult.STUCK -> RepairStage.STUCK
        RepairResult.LEFT_OUT -> RepairStage.LEFT_OUT
        RepairResult.REFUSED -> RepairStage.REFUSED
    }

/** Whether the helper of [pid] is being asked for the permission now. */
private fun AutoSetupState.asking(pid: Int): Boolean = grant == GrantMark(pid, GrantStage.GRANTING)

/** Whether accessibility is being turned on or repaired: both write the list, so only one at a time. */
private val AutoSetupState.busy: Boolean
    get() = accessibility == SwitchStage.SWITCHING || repair == RepairStage.REPAIRING

/** Repairs after which none is tried again until the service is bound: they would end the same. */
private val GAVE_UP = setOf(RepairStage.STUCK, RepairStage.REFUSED, RepairStage.KEEPS_STOPPING)

/**
 * How a write of the accessibility settings fails ([SwitchStage]): after one in this process,
 * [AutoSetup.reprobe] turns accessibility on again, and the setup says it was not saved.
 */
internal val FAILED_WRITES: Set<SwitchStage> = setOf(SwitchStage.NOT_KEPT, SwitchStage.REFUSED)

private const val TAG = "PhoneAgentSetup"
