package dev.phoneagent.app.adb

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import dev.phoneagent.core.adb.ConnectFailure
import dev.phoneagent.core.adb.IdentityLoad
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.core.adb.PortCache
import dev.phoneagent.core.adb.PortSearchResult
import dev.phoneagent.core.adb.PortSource
import java.util.WeakHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Why no pairing is on record ([AdbPairingRecord.notPaired]). */
internal enum class NotPairedReason {
    /** No pairing has succeeded since the app's data was created. */
    NEVER_PAIRED,

    /**
     * The paired identity was replaced: its key was gone, or could not be used (the keystore key
     * was lost, or the file was damaged) and pairing again set it aside. The device does not know
     * the new one.
     */
    IDENTITY_REPLACED,

    /** The user unpaired ([AdbPairingRecord.forget]), and has not paired since. */
    USER_UNPAIRED,
}

/**
 * What the built-in adb client remembers between processes, in [prefs]: whether the current
 * identity is paired and, when not, why, and the fingerprint of the identity that paired; how many
 * times in a row adbd refused it; the port a helper last handed off through; and whether the user
 * stopped automatic launches. What the user takes back is written at once ([stopLaunches],
 * [forget]). The rest is written with `apply`: a write lost with the process only makes the next
 * search longer, asks for one pairing more, or counts one refusal less. Each change reads what it
 * changes and writes it under one lock per [prefs], which every record on them shares: the
 * preferences make a single read or `apply` safe, not the two together, and a search, a launch and
 * a pairing may end at once.
 *
 * Anything on this device can pose as adbd (ADR 2026-11-03-adb-trust-model), so nothing it can
 * answer is taken as final: a refusal keeps the pairing, and a port is cached only after a helper,
 * which the handoff checks, came through it.
 */
internal class AdbPairingRecord(
    preferences: Lazy<SharedPreferences>,
) {
    constructor(prefs: SharedPreferences) : this(lazyOf(prefs))

    private val prefs by preferences
    private val lock by lazy { changeLockOf(prefs) }

    /** Whether a pairing succeeded with the current identity. */
    val isPaired: Boolean get() = prefs.getBoolean(KEY_PAIRED, false)

    /**
     * Why no pairing is on record, or `null` when one is. A reason this version does not know (one
     * a later version stored) reads as [NotPairedReason.NEVER_PAIRED].
     */
    val notPaired: NotPairedReason?
        get() {
            if (isPaired) return null
            val stored = prefs.getString(KEY_NOT_PAIRED, null)
            return NotPairedReason.entries.firstOrNull { it.name == stored } ?: NotPairedReason.NEVER_PAIRED
        }

    /**
     * How many searches in a row ended on UNAUTHORIZED, with no launch connecting and no pairing
     * succeeding since: 0 when none did. Searches that fail otherwise say nothing about our key and
     * leave it. Kept across processes, where a launch report's run starts over (design §8.2).
     */
    val refusals: Int get() = prefs.getInt(KEY_REFUSALS, 0)

    /** Whether the last search ended on UNAUTHORIZED, with nothing connecting since: [refusals] > 0. */
    val lastRefused: Boolean get() = refusals > 0

    /**
     * Whether the user stopped automatic launches ([stopLaunches]), with neither [resumeLaunches]
     * nor a pairing since.
     */
    val launchesStopped: Boolean get() = prefs.getBoolean(KEY_LAUNCHES_STOPPED, false)

    /** Whether a helper may be launched without the user asking for it: paired, and not [launchesStopped]. */
    val launchesAllowed: Boolean get() = isPaired && !launchesStopped

    /**
     * Calls [changed] after each change written to the record (on the main thread), until the
     * result is closed. The result holds the listener, which the preferences hold only weakly: it
     * stops when the result is no longer reachable.
     */
    fun addListener(changed: () -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> changed() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /**
     * The cache `AdbConnectPort` reads; what it saves there (its first connection) is dropped, since
     * [connectionEnded] caches a port only once a helper handed off through it.
     */
    val portCache: PortCache =
        object : PortCache {
            override fun load(): Int? = prefs.getInt(KEY_PORT, 0).takeIf { it in 1..MAX_PORT }

            override fun save(port: Int) = Unit
        }

    /**
     * The identity loaded as [origin], with [fingerprint] (`AdbIdentity.fingerprint`). A created or
     * replaced identity, or a stored one other than the identity that paired, is one the device does
     * not know: a pairing on record is dropped, as [NotPairedReason.IDENTITY_REPLACED]. The
     * fingerprint covers a process that died after the identity file was replaced and before this
     * call: the next process loads the new identity as stored. A pairing recorded without a
     * fingerprint (by a build before it was kept) is judged by [origin] alone. Without a pairing,
     * the reason stays as it was.
     */
    fun identityLoaded(
        origin: IdentityLoad.Origin,
        fingerprint: String,
    ): Unit =
        lock.withLock {
            if (!isPaired) return
            val paired = prefs.getString(KEY_FINGERPRINT, null)
            val other = paired != null && paired != fingerprint
            if (origin == IdentityLoad.Origin.STORED && !other) return
            // What happened only: pairing loads a new identity too, as the user pairs already.
            Log.w(TAG, "the paired adb identity was replaced (${if (other) "another key" else "$origin"})")
            prefs.edit {
                putBoolean(KEY_PAIRED, false)
                putString(KEY_NOT_PAIRED, NotPairedReason.IDENTITY_REPLACED.name)
            }
        }

    /**
     * The user stops automatic launches, in later processes too. Written before this returns: lost
     * with the process, the next one would launch against the user's word. `false` when it did not
     * reach the disk: then only this process has it, and calling this again tries once more.
     */
    fun stopLaunches(): Boolean = lock.withLock { prefs.editNow { putBoolean(KEY_LAUNCHES_STOPPED, true) } }

    /** Takes [stopLaunches] back; `false` when there was nothing to take back. */
    fun resumeLaunches(): Boolean =
        lock.withLock {
            launchesStopped.also { stopped -> if (stopped) prefs.edit { remove(KEY_LAUNCHES_STOPPED) } }
        }

    /**
     * A pairing with the identity of [fingerprint] ended as [result]; success records it, and lets
     * automatic launches go on: the user pairs to have the helper.
     */
    fun pairingEnded(
        result: PairingResult,
        fingerprint: String,
    ) {
        if (result !is PairingResult.Paired) return
        lock.withLock {
            prefs.edit {
                putBoolean(KEY_PAIRED, true)
                putString(KEY_FINGERPRINT, fingerprint)
                remove(KEY_NOT_PAIRED)
                remove(KEY_LAUNCHES_STOPPED)
                putRefusals(0)
            }
        }
    }

    /**
     * The user unpaired: nothing of the pairing stays on record, its refusals and port included,
     * but that they did, until a pairing succeeds. Written before this returns, as the key is
     * deleted next: a process that finds itself paired with no key would make one and connect with
     * it. `false` when it did not reach the disk: then only this process has it, and calling this
     * again tries once more.
     */
    fun forget(): Boolean =
        lock.withLock {
            prefs.editNow {
                putBoolean(KEY_PAIRED, false)
                putString(KEY_NOT_PAIRED, NotPairedReason.USER_UNPAIRED.name)
                remove(KEY_FINGERPRINT)
                putRefusals(0)
                remove(KEY_PORT)
                remove(KEY_LAUNCHES_STOPPED)
            }
        }

    /**
     * A search ended with [result]. A search that tried the cached port and did not connect on it
     * forgets it, whatever the failure there (refused, no answer, TLS, unreachable): something posing
     * as adbd may hold it, and each later search would wait on it first. The next search then asks
     * mDNS and the scan; a port connected to is cached only by a handoff ([connectionEnded]).
     */
    fun searchEnded(result: PortSearchResult): Unit =
        lock.withLock {
            when (result) {
                is PortSearchResult.Connected -> connectedThrough(result.source)
                is PortSearchResult.Failed -> failed(result)
            }
        }

    /**
     * A search connected through [source]. The cached port, when there is one, is always tried
     * first (`AdbConnectPort`): unless [source] is the cache, it did not take us, and is forgotten.
     */
    private fun connectedThrough(source: PortSource) {
        if (source != PortSource.CACHE && portCache.load() != null) prefs.edit { remove(KEY_PORT) }
    }

    /**
     * A failed search: one that tried the cached port forgets it. One that ended on UNAUTHORIZED
     * (already tried twice by `AdbConnectPort`): adbd no longer knows our key, or something posing
     * as adbd answered first. The pairing is kept and the next request tries again; the refusal is
     * counted, and the cached port is forgotten too.
     */
    private fun failed(failed: PortSearchResult.Failed) {
        val cached = portCache.load()
        val triedCached = failed.tried.any { it.port == cached }
        val refused = failed.lastFailure?.reason == ConnectFailure.UNAUTHORIZED
        if (refused) Log.w(TAG, "adbd refused our key twice; the pairing is kept")
        if (triedCached || refused) {
            prefs.edit {
                if (refused) putRefusals(refusals + 1)
                remove(KEY_PORT)
            }
        }
    }

    /**
     * A launch on a connection to [port] ended with [outcome]: something took our key, so the
     * refusals start over. A handoff caches [port]; no handoff, or a command that failed, forgets the
     * cached port (something posing as adbd may hold it), so the next search asks mDNS and the
     * scan. Other outcomes leave the cache.
     */
    fun connectionEnded(
        port: Int,
        outcome: LaunchOutcome,
    ): Unit =
        lock.withLock {
            prefs.edit {
                putRefusals(0)
                when (outcome) {
                    is LaunchOutcome.Launched -> putInt(KEY_PORT, port)

                    is LaunchOutcome.NoHandoff, is LaunchOutcome.CommandFailed -> remove(KEY_PORT)

                    // The first two handed nothing to the endpoint; the rest never come from a connection.
                    LaunchOutcome.AlreadyConnected, is LaunchOutcome.NoNonce, is LaunchOutcome.NotPaired,
                    LaunchOutcome.WirelessDebuggingOff, LaunchOutcome.Unauthorized, is LaunchOutcome.NoConnection,
                    is LaunchOutcome.TooManyEarlyExits, LaunchOutcome.IdentityUnusable,
                    -> Unit
                }
            }
        }
}

/**
 * The lock of each preferences instance a record was made on. A context hands out one instance per
 * preferences file in a process, so every record on the same file shares one lock. Weak keys: an
 * entry goes once nothing holds its preferences any more.
 */
private val changeLocks = WeakHashMap<SharedPreferences, ReentrantLock>()

private fun changeLockOf(prefs: SharedPreferences): ReentrantLock =
    synchronized(changeLocks) { changeLocks.getOrPut(prefs) { ReentrantLock() } }

/**
 * Writes [change] before this returns; `false` when it did not reach the disk. This process reads it
 * either way, and writing the same again tries the disk once more.
 */
@Suppress("UseKtx") // androidx's edit(commit = true) drops what commit returns.
internal fun SharedPreferences.editNow(change: SharedPreferences.Editor.() -> Unit): Boolean =
    edit().also(change).commit()

/**
 * Records [count] refusals in a row, none as no entry. The boolean that builds before the count
 * kept (never released) is dropped here, not read.
 */
private fun SharedPreferences.Editor.putRefusals(count: Int) {
    if (count == 0) remove(KEY_REFUSALS) else putInt(KEY_REFUSALS, count)
    remove(KEY_REFUSED_BEFORE)
}

private const val TAG = "PhoneAgentBuiltinAdb"
private const val KEY_PAIRED = "paired"
private const val KEY_NOT_PAIRED = "not_paired"
private const val KEY_FINGERPRINT = "fingerprint"
private const val KEY_REFUSALS = "refusals"
private const val KEY_REFUSED_BEFORE = "refused"
private const val KEY_PORT = "port"
private const val KEY_LAUNCHES_STOPPED = "launches_stopped"
private const val MAX_PORT = 65_535
