package dev.phoneagent.app.adb

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.helper.HelperState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Timing of automatic helper launches, validated on construction (AGENTS §4).
 *
 * @property orphanResumeMs at process start, how long a helper of the previous app process gets to
 *   hand off again with its resume nonce before a new one is launched. Such a helper notices the app
 *   at once and, when that fails, waits 1, 3 and 10 s between retries (`HelperLifecycle`): the
 *   default covers the tries at 0, 1 and 4 s. Launching at once would start a second helper next to
 *   it on every app restart. 0..[MAX_WAIT_MS].
 * @property handoffTimeoutMs after the launch command ran, how long to wait for the handoff,
 *   1..[MAX_WAIT_MS].
 * @property minLaunchIntervalMs the least time between the starts of two launches, so a helper that
 *   dies at once is not relaunched in a tight loop, 0..[MAX_WAIT_MS]. A launch that found wireless
 *   debugging off does not count.
 * @property earlyExitWindowMs a helper that dies within this long after its handoff exited early,
 *   1..[MAX_WAIT_MS].
 * @property earlyExitBackoffMs the least time between the starts of two launches after 1, 2, …
 *   consecutive early exits; the last entry holds for all later ones. Not empty, non-decreasing,
 *   each [minLaunchIntervalMs]..[MAX_WAIT_MS].
 * @property maxEarlyExits after this many consecutive early exits no helper is launched by itself
 *   ([LaunchOutcome.TooManyEarlyExits]) until a pairing succeeds again, a helper outlives
 *   [earlyExitWindowMs], or the process restarts; 1..[MAX_EARLY_EXITS].
 */
internal data class LaunchConfig(
    val orphanResumeMs: Long = 5_000,
    val handoffTimeoutMs: Long = 15_000,
    val minLaunchIntervalMs: Long = 10_000,
    val earlyExitWindowMs: Long = 30_000,
    val earlyExitBackoffMs: List<Long> = DEFAULT_EARLY_EXIT_BACKOFF_MS,
    val maxEarlyExits: Int = 5,
) {
    init {
        require(orphanResumeMs in 0..MAX_WAIT_MS) { "orphanResumeMs must be 0..$MAX_WAIT_MS, got $orphanResumeMs" }
        require(
            handoffTimeoutMs in 1..MAX_WAIT_MS,
        ) { "handoffTimeoutMs must be 1..$MAX_WAIT_MS, got $handoffTimeoutMs" }
        require(minLaunchIntervalMs in 0..MAX_WAIT_MS) {
            "minLaunchIntervalMs must be 0..$MAX_WAIT_MS, got $minLaunchIntervalMs"
        }
        require(earlyExitWindowMs in 1..MAX_WAIT_MS) {
            "earlyExitWindowMs must be 1..$MAX_WAIT_MS, got $earlyExitWindowMs"
        }
        require(
            earlyExitBackoffMs.isNotEmpty() &&
                earlyExitBackoffMs.all { it in minLaunchIntervalMs..MAX_WAIT_MS } &&
                earlyExitBackoffMs.zipWithNext().all { (shorter, longer) -> shorter <= longer },
        ) {
            "earlyExitBackoffMs must be non-empty, non-decreasing and within " +
                "$minLaunchIntervalMs..$MAX_WAIT_MS, got $earlyExitBackoffMs"
        }
        require(maxEarlyExits in 1..MAX_EARLY_EXITS) {
            "maxEarlyExits must be 1..$MAX_EARLY_EXITS, got $maxEarlyExits"
        }
    }

    /** The least time between launch starts after [earlyExits] consecutive early exits. */
    fun intervalAfter(earlyExits: Int): Long =
        if (earlyExits == 0) minLaunchIntervalMs else earlyExitBackoffMs[minOf(earlyExits, earlyExitBackoffMs.size) - 1]

    companion object {
        const val MAX_WAIT_MS: Long = 120_000
        const val MAX_EARLY_EXITS: Int = 100
        val DEFAULT_EARLY_EXIT_BACKOFF_MS: List<Long> = listOf(10_000, 30_000, 120_000)
    }
}

/**
 * Launches the helper by itself (phase1 §2.2):
 * - when the helper client reports [HelperState.NeedsLaunch] (the helper died, or a stale one was
 *   turned away), also when that happened before [start];
 * - at process start, when still no helper is connected after [LaunchConfig.orphanResumeMs];
 * - when wireless debugging is turned on while no helper is connected ([watchWireless]), as the user
 *   does after a restart. This only asks for a launch; nothing here turns the setting on.
 *
 * Never inside the listener: HelperClient may call listeners under its admission lock, and a launch
 * waits for a handoff, which needs that lock. Requests only start a coroutine in [scope]. One launch
 * runs at a time; requests that arrive meanwhile make one more run after it, and a run does nothing
 * when a helper is connected by then. Runs start at least [LaunchConfig.minLaunchIntervalMs] apart
 * (by [clock]). A run waiting out that time wakes at every helper state change and at [paired], and
 * looks again at the limit, the count and the time: what it read before the wait may be out of date.
 * A run that found wireless debugging off tried nothing and holds no later one up.
 * A failed launch is logged and not retried until the next request: a helper state change, wireless
 * debugging turned on, or [paired] ([startIfPaired] after a pairing succeeded again).
 *
 * A helper that dies within [LaunchConfig.earlyExitWindowMs] of its handoff (by anyone) exited
 * early. Consecutive early exits stretch the time between launch starts
 * ([LaunchConfig.earlyExitBackoffMs]), and at [LaunchConfig.maxEarlyExits] no launch is made: each
 * request is logged as [LaunchOutcome.TooManyEarlyExits] instead. The count starts over when a
 * helper dies after the window, at [paired] and [retryNow], and with the process.
 *
 * Each run that ends without finding a helper connected is also published to [reports], for the
 * setup screens: the launch's [LaunchKind] (also [LaunchKind.TOO_MANY_EARLY_EXITS] at the limit,
 * [LaunchKind.IDENTITY_UNREADABLE] when the key store failed, and [LaunchKind.UNEXPECTED_FAILURE]
 * when the launch threw anything else but a cancellation), with how many runs in a row ended so.
 * Every round of runs that ends, however it ended (a request that found one running joins its
 * round), counts in [rounds]: the setup's retry waits for one, since not every end reports.
 * [paired] takes back a report of [LaunchKind.IDENTITY_UNUSABLE], and one from a launch that
 * started before it is not published: the pairing replaced the identity that launch could not use.
 */
@Suppress("LongParameterList", "TooManyFunctions") // The parts the companion wires; one state machine under one lock.
internal class HelperAutoLaunch(
    private val helper: HelperLauncher.Helper,
    private val launch: suspend () -> LaunchOutcome,
    /** The launches' own, with a job: [stop] cancels it. */
    private val scope: CoroutineScope,
    private val config: LaunchConfig,
    private val reports: MutableStateFlow<LaunchReport?> = MutableStateFlow(null),
    private val rounds: MutableStateFlow<Long> = MutableStateFlow(0),
    /**
     * Calls what it is given with each new value of the wireless debugging setting, `null` when
     * unreadable, on any thread, until closed ([WirelessDebuggingSetting.watch]).
     */
    private val watchWireless: ((Boolean?) -> Unit) -> AutoCloseable = { AutoCloseable {} },
    private val clock: () -> Long,
) {
    private val lock = Any()
    private var running = false
    private var again = false
    private var lastStart: Long? = null

    /** When the helper now connected handed off; null while none is. Guarded by [lock]. */
    private var handedOffAt: Long? = null

    /** Consecutive early exits. Guarded by [lock]. */
    private var earlyExits = 0

    /** How many times [paired] was called. Guarded by [lock]. */
    private var pairings = 0L

    /** Bumped after each helper state change and pairing, which a waiting run must look at again. */
    private val changes = MutableStateFlow(0L)

    /** Starts watching; closing the result stops it (a launch already running finishes). */
    fun start(): AutoCloseable {
        val listening = helper.addListener(::changed)
        // A helper turned away before the listener was added (it hands off as this process
        // starts) is reported to no one.
        if (helper.state is HelperState.NeedsLaunch) requestLaunch()
        val startup =
            scope.launch {
                delay(config.orphanResumeMs)
                if (helper.state !is HelperState.Connected) requestLaunch()
            }
        val watching = watchWireless(::wirelessChanged)
        return AutoCloseable {
            listening.close()
            startup.cancel()
            watching.close()
        }
    }

    /**
     * Ends the launches for good, once what [start] returned is closed: cancels the one under way
     * and returns when it has ended. No request launches anything after, nor one from a callback
     * that was under way. The last report is taken back, and the round cut off counts as ended.
     */
    internal suspend fun stop() {
        scope.coroutineContext.job.cancelAndJoin()
        reports.value = null
        rounds.update { it + 1 }
    }

    /**
     * Wireless debugging changed: now [on], or `null` when it cannot be read, which the launcher
     * takes for on as well ([HelperLauncher.launch] tries then).
     */
    private fun wirelessChanged(on: Boolean?) {
        if (on != false && helper.state !is HelperState.Connected) requestLaunch()
    }

    private fun changed(state: HelperState) {
        if (state is HelperState.Connected) synchronized(lock) { handedOffAt = clock() }
        if (state is HelperState.NeedsLaunch) exited(state.reason)
        changes.update { it + 1 }
        if (state is HelperState.NeedsLaunch) requestLaunch()
    }

    /** Counts an early exit of the connected helper, or starts the count over after a later one. */
    private fun exited(reason: HelperState.LaunchReason) {
        synchronized(lock) {
            val since = handedOffAt ?: return
            handedOffAt = null
            // A stale helper turned away is not the connected one dying.
            if (reason != HelperState.LaunchReason.HelperDied) return
            earlyExits = if (clock() - since < config.earlyExitWindowMs) earlyExits + 1 else 0
        }
    }

    /**
     * A pairing succeeded: the early-exit count starts over, and a launch is requested at once. A
     * report of an identity a launch could not use is taken back: the pairing replaced it.
     */
    internal fun paired() {
        synchronized(lock) {
            pairings++
            reports.update { last -> last?.takeUnless { it.kind == LaunchKind.IDENTITY_UNUSABLE } }
        }
        startOver()
    }

    /**
     * The user asked to try again (the setup screen's "try again", after any failed launch): as
     * after a pairing, the early-exit count starts over and a launch is requested at once.
     */
    internal fun retryNow() = startOver()

    private fun startOver() {
        synchronized(lock) { earlyExits = 0 }
        changes.update { it + 1 }
        requestLaunch()
    }

    /**
     * Requests a launch: one runs now, or after the one running, at least
     * [LaunchConfig.intervalAfter] the early exits so far after the previous start; it does nothing
     * when a helper is connected by then. Never waits; safe to call from any thread, also under the
     * helper client's lock.
     */
    internal fun requestLaunch() {
        synchronized(lock) {
            if (running) {
                again = true
                return
            }
            running = true
        }
        scope.launch {
            var more = true
            try {
                while (more) {
                    launchUnlessConnected()
                    more =
                        synchronized(lock) {
                            again.also {
                                again = false
                                running = it
                            }
                        }
                }
            } finally {
                // Cancelled or failed inside a run: requests queued behind it are dropped, and the
                // next request starts afresh.
                if (more) {
                    synchronized(lock) {
                        running = false
                        again = false
                    }
                }
                rounds.update { it + 1 }
            }
        }
    }

    private suspend fun launchUnlessConnected() {
        while (true) {
            val seen = changes.value
            val exits = synchronized(lock) { earlyExits }
            if (exits >= config.maxEarlyExits) {
                Log.w(TAG, "helper launch: ${LaunchOutcome.TooManyEarlyExits(exits).logged()}")
                report(LaunchKind.TOO_MANY_EARLY_EXITS, null)
                return
            }
            if (helper.state is HelperState.Connected) return
            val wait = lastStart?.let { it + config.intervalAfter(exits) - clock() } ?: 0
            if (wait <= 0) break
            // An exit counted, a pairing or a handoff meanwhile changes what the wait was for.
            withTimeoutOrNull(wait) { changes.first { it != seen } }
        }
        val before = lastStart
        lastStart = clock()
        val pairing = synchronized(lock) { pairings }
        val kind = launchLogged()
        // Nothing was tried, so turning wireless debugging on right after need not wait.
        if (kind == LaunchKind.WIRELESS_DEBUGGING_OFF) lastStart = before
        report(kind, pairing)
    }

    /**
     * Publishes [kind]; for a launch, [pairing] is [pairings] when it started. An identity it could
     * not use is not published once a pairing came since ([paired]).
     */
    private fun report(
        kind: LaunchKind,
        pairing: Long?,
    ) {
        val at = clock()
        synchronized(lock) {
            if (kind == LaunchKind.IDENTITY_UNUSABLE && pairing != pairings) return
            val exits = earlyExits
            reports.update { last -> LaunchReport(kind, at, if (last?.kind == kind) last.repeats + 1 else 1, exits) }
        }
    }

    /**
     * Launches, and says how it ended, logged. A failure is a kind too, so the setup shows it and
     * offers to try again: an IOException is the identity store's; any other exception but
     * cancellation, and a class that fails to link or initialize, is unexpected. The next request
     * tries again either way; cancellation and the VM's own errors go on.
     */
    @Suppress("TooGenericExceptionCaught") // System code below the launcher may throw anything.
    private suspend fun launchLogged(): LaunchKind =
        try {
            launch().also { Log.i(TAG, "helper launch: ${it.logged()}") }.kind()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: IOException) {
            // Only the classes along the causes: the messages may come from the Keystore.
            Log.e(TAG, "helper launch failed: ${failed.causeClasses()}")
            LaunchKind.IDENTITY_UNREADABLE
        } catch (unexpected: Exception) {
            // Left to the scope, it would leave the last report standing. Its message may hold an
            // address or a port: only its class is logged.
            Log.e(TAG, "helper launch failed: ${unexpected.javaClass.name}")
            LaunchKind.UNEXPECTED_FAILURE
        } catch (unlinked: LinkageError) {
            // A class or method this ROM lacks, or a static initializer that threw: left to the
            // scope, it too would leave the last report standing. Only the classes along the causes.
            // The VM's own errors (out of memory, stack overflow) are not caught.
            Log.e(TAG, "helper launch failed: ${unlinked.causeClasses()}")
            LaunchKind.UNEXPECTED_FAILURE
        }

    companion object {
        private val slot = AutoLaunchSlot()

        private val reported = MutableStateFlow<LaunchReport?>(null)

        /** The last automatic launch in this process ([HelperAutoLaunch]), or `null` before the first. */
        val reports: StateFlow<LaunchReport?> = reported.asStateFlow()

        private val ended = MutableStateFlow(0L)

        /** How many rounds of automatic launches ended in this process, however they ended. */
        val rounds: StateFlow<Long> = ended.asStateFlow()

        /**
         * Logs what reached the launches' scope uncaught (an error of the VM itself): only the
         * classes along its causes, as for the failures [launchLogged] reports.
         */
        internal val logCrashes: CoroutineExceptionHandler =
            CoroutineExceptionHandler { _, failure -> Log.e(TAG, "helper launch crashed: ${failure.causeClasses()}") }

        /**
         * When the built-in client is supported and paired, and the user did not stop automatic
         * launches ([stopLaunches]): the first call starts automatic launches
         * in this process, and every later one requests a launch at once ([paired], so still
         * [LaunchConfig.minLaunchIntervalMs] after the previous start). Otherwise does nothing (the
         * developer path stays `scripts/start-helper.sh`). Called at process start and again after
         * a pairing succeeds: the user paired again after NotPaired or Unauthorized, and nothing
         * else would request the launch, since the helper state does not change. Once the user
         * unpaired it deletes what that left of the key ([BuiltinAdb.deleteKeyLeft]). It reads the
         * pairing record and may create the client's directory: not on the main thread
         * (PhoneAgentApplication hands it to a background executor).
         */
        fun startIfPaired(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val app = context.applicationContext
            val record = pairingRecordOf(app)
            if (startIfAllowed(slot, record) { create(app, BuiltinAdb.of(app)) }) {
                Log.i(TAG, "automatic helper launches on")
            }
            if (record.notPaired == NotPairedReason.USER_UNPAIRED) BuiltinAdb.of(app).deleteKeyLeft()
        }

        /**
         * The user asked to try again: when automatic launches are on, the early-exit count starts
         * over and a launch is requested at once ([retryNow]); otherwise as [startIfPaired]. Like
         * that, it may read the pairing record from disk: not on the main thread.
         */
        fun retryNow(context: Context) {
            if (!slot.retry()) startIfPaired(context)
        }

        /**
         * The user stops automatic launches ([dev.phoneagent.app.adb.stopLaunches], which calls
         * [noted]): none in this process or, once saved, a later one, until [resumeLaunches] or a
         * pairing. A helper that runs goes on. Suspends while a launch is cut off, and writes the
         * disk: not on the main thread.
         */
        suspend fun stopLaunches(
            context: Context,
            noted: (saved: Boolean) -> Unit,
        ) = stopLaunches(slot, pairingRecordOf(context), noted)

        /**
         * The user lets automatic launches go on: when they were stopped ([stopLaunches]), as
         * [startIfPaired]; otherwise does nothing. Reads and writes the disk: not on the main thread.
         */
        fun resumeLaunches(context: Context) {
            if (pairingRecordOf(context).resumeLaunches()) startIfPaired(context)
        }

        /**
         * The user unpairs ([dev.phoneagent.app.adb.unpair]). `false` when some of it did not get
         * done. Suspends while a launch is cut off and a pairing under way ends, and blocks
         * on the helper, the disk and the Keystore: not on the main thread.
         */
        suspend fun unpair(context: Context): Boolean {
            // Without the built-in client there is no pairing.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            val adb = BuiltinAdb.of(context)
            return unpair(slot, adb, HelperClient.of(context)::forgetHelpers)
        }

        /** What [startIfPaired] starts: automatic launches of [app]'s helper through [adb]. */
        @RequiresApi(Build.VERSION_CODES.S)
        internal fun create(
            app: Context,
            adb: BuiltinAdb,
            dispatcher: CoroutineDispatcher = Dispatchers.Default,
        ): HelperAutoLaunch {
            val config = LaunchConfig()
            val helper = helperOf(HelperClient.of(app))
            val command = HelperLaunchCommand.of(app.applicationInfo.sourceDir, app.packageName)
            val launcher = HelperLauncher(adb, helper, command, config.handoffTimeoutMs)
            val scope = CoroutineScope(SupervisorJob() + dispatcher + logCrashes)
            return HelperAutoLaunch(
                helper,
                launcher::launch,
                scope,
                config,
                reported,
                ended,
                { changed -> WirelessDebuggingSetting.watch(app.contentResolver, changed = changed) },
                SystemClock::elapsedRealtime,
            )
        }

        /** The app's helper client as the launcher sees it. */
        fun helperOf(client: HelperClient): HelperLauncher.Helper =
            object : HelperLauncher.Helper {
                override val state: HelperState get() = client.state

                override fun addListener(listener: (HelperState) -> Unit): AutoCloseable = client.addListener(listener)

                override fun issueLaunchNonce(): String = client.issueLaunchNonce()
            }
    }
}

/**
 * The user unpairs: nothing of ours reaches this device's adbd again until a pairing succeeds. In
 * order, as each step could be undone by what the ones before it end: automatic launches in [slot]
 * stop, the one under way included, which may still have a helper hand off or cache its port; every
 * helper goes ([forgetHelpers]: `HelperClient.forgetHelpers`, which its death would have launched
 * again); then [adb] forgets the pairing and its key ([BuiltinAdb.forget]). A step that fails,
 * logged by its classes, does not keep the next from being done: `false` then, and unpairing again
 * does what is left. A pairing that ends meanwhile is forgotten too, and starts no launches. What the system
 * keeps, the app in its list of paired devices, only the user can remove.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal suspend fun unpair(
    slot: AutoLaunchSlot,
    adb: BuiltinAdb,
    forgetHelpers: () -> Unit,
): Boolean =
    slot.whileStopped {
        val helpersForgotten = succeeded(forgetHelpers)
        adb.forget() && helpersForgotten
    }

/** Whether [forgetHelpers] went through. */
@Suppress("TooGenericExceptionCaught") // The preferences or the Binder: whichever it is, the pairing must still go.
private fun succeeded(forgetHelpers: () -> Unit): Boolean =
    try {
        forgetHelpers()
        true
    } catch (failed: RuntimeException) {
        // Only the classes along the causes: a message may hold a path.
        Log.w(TAG, "not every helper was forgotten: ${failed.causeClasses()}")
        false
    }

/**
 * [AutoLaunchSlot.startOrRequest] in [slot], while [record] allows it
 * ([AdbPairingRecord.launchesAllowed]); `false` otherwise too. Read under the slot's lock, so a
 * start that is under way as the user stops the launches or unpairs is either stopped by that or
 * finds them not allowed.
 */
internal fun startIfAllowed(
    slot: AutoLaunchSlot,
    record: AdbPairingRecord,
    create: () -> HelperAutoLaunch,
): Boolean = slot.startOrRequest({ record.launchesAllowed }, create)

/**
 * The user stops automatic launches: noted in [record] first, which later starts read, then those
 * in [slot] end, the one under way included. [noted] is called in between, as ending them may take
 * a while: `false` when the note did not reach the disk, so that it holds for this process only. No
 * helper is stopped; one that this launch started may still hand off.
 */
internal suspend fun stopLaunches(
    slot: AutoLaunchSlot,
    record: AdbPairingRecord,
    noted: (saved: Boolean) -> Unit,
) {
    noted(record.stopLaunches())
    slot.whileStopped { }
}

private const val TAG = "PhoneAgentHelperLaunch"

/** Holds the process's one [HelperAutoLaunch]; [startOrRequest] makes and starts it on first use. */
internal class AutoLaunchSlot {
    private class Started(
        val auto: HelperAutoLaunch,
        val watching: AutoCloseable,
    )

    private var started: Started? = null

    /** While [whileStopped] runs. Guarded by this, as [started]. */
    private var stopped = false

    /** One [whileStopped] at a time. */
    private val stopping = Mutex()

    /**
     * Starts what [create] makes, the first time, and returns `true`; afterwards tells that instance
     * a pairing succeeded ([HelperAutoLaunch.paired]: a launch is requested at once) and returns
     * `false`. It runs until [whileStopped], during which nothing starts. Not [allowed], by default
     * always, does neither; that is asked under this slot's lock.
     */
    @Synchronized
    fun startOrRequest(
        allowed: () -> Boolean = { true },
        create: () -> HelperAutoLaunch,
    ): Boolean {
        if (!allowed()) return false
        started?.auto?.paired()
        val starts = !stopped && started == null
        if (starts) started = create().let { Started(it, it.start()) }
        return starts
    }

    /** Tells the started instance the user asked to try again ([HelperAutoLaunch.retryNow]); `false` when none is. */
    @Synchronized
    fun retry(): Boolean {
        val auto = started?.auto ?: return false
        auto.retryNow()
        return true
    }

    /**
     * Stops the started instance for good, waits for the launch under way to end, and runs [block]
     * with nothing started, which [startOrRequest] does again only after.
     */
    suspend fun <T> whileStopped(block: suspend () -> T): T =
        stopping.withLock {
            val last =
                synchronized(this) {
                    stopped = true
                    started.also { started = null }
                }
            try {
                last?.watching?.close()
                last?.auto?.stop()
                block()
            } finally {
                synchronized(this) { stopped = false }
            }
        }
}
