/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/setup/BuiltinShellManager.kt and
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/adb/AndroidAdb.kt).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: English documentation; written against PhoneAgent's core.adb;
 * the scan covers loopback only; UNAUTHORIZED is recorded but keeps the pairing; the port is cached
 * only after a handoff; no SystemProperties port lookup and no manual port.
 */
package dev.phoneagent.app.adb

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.core.adb.AdbClient
import dev.phoneagent.core.adb.AdbCommand
import dev.phoneagent.core.adb.AdbConnectPort
import dev.phoneagent.core.adb.AdbEndpoint
import dev.phoneagent.core.adb.AdbIdentity
import dev.phoneagent.core.adb.AdbService
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.AdbSession
import dev.phoneagent.core.adb.CommandResult
import dev.phoneagent.core.adb.IdentityLoad
import dev.phoneagent.core.adb.LocalPortScan
import dev.phoneagent.core.adb.PairingCode
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.core.adb.PortSearchConfig
import dev.phoneagent.core.adb.PortSearchResult
import dev.phoneagent.core.adb.PortSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * This app's built-in wireless adb client (phase1 §7.1 step ④), wired for Android: the identity
 * sealed in app-private storage, the pairing record and the port cache in [record], mDNS through
 * [finder], and the local scan on loopback only (the trust model, ADR 2026-11-03-adb-trust-model).
 * [search] uses `AdbConnectPort`, which already tries an UNAUTHORIZED endpoint a second time; one
 * that is still UNAUTHORIZED is recorded ([lastRefused]) and forgets the cached port, but keeps the
 * pairing: anything on this device can answer so. A launch on a connection caches its port only
 * when a helper handed off ([AdbPairingRecord.connectionEnded]). Needs Android 12, for
 * [ConscryptKeyExporter].
 */
@RequiresApi(Build.VERSION_CODES.S)
@Suppress("LongParameterList") // The Android parts create() wires, and the pairing call only tests replace.
internal class BuiltinAdb(
    private val store: AsideKeyStore,
    private val record: AdbPairingRecord,
    private val finder: AdbServiceFinder,
    private val identityName: String,
    /** The last resort of [search]: a scan of loopback only. */
    private val scan: () -> LocalPortScan,
    private val wirelessDebugging: () -> Boolean?,
    /** One pairing of [pair]: by default a real [AdbClient] with [ConscryptKeyExporter]; only tests pass another. */
    private val pairAt: suspend (AdbIdentity, AdbEndpoint, PairingCode) -> PairingResult = { identity, endpoint, code ->
        AdbClient(identity, ConscryptKeyExporter).pair(endpoint, code)
    },
) : HelperLauncher.Adb {
    /**
     * One [pair] or [forget] at a time, so that no pairing under way ends on record once forgotten.
     * Taken before [identityLock]; a launch reading the identity does not wait for a pairing.
     */
    private val pairLock = Mutex()
    private val identityLock = Mutex()
    private var identity: AdbIdentity? = null
    private val unpaired = UnpairedKey(store, record)

    /** Whether some of the key the user unpaired is still stored ([UnpairedKey.left]). */
    val keyLeft: StateFlow<Boolean> get() = unpaired.left

    /** Whether a pairing succeeded with the current identity. */
    val isPaired: Boolean get() = record.isPaired

    override val notPaired: NotPairedReason? get() = record.notPaired

    /** Whether adbd refused our key in a search, and no launch connected and no pairing succeeded since. */
    val lastRefused: Boolean get() = record.lastRefused

    /** Whether wireless debugging is on; null when this app cannot read the setting. */
    override fun wirelessDebuggingOn(): Boolean? = wirelessDebugging()

    /**
     * The identity for a launch, loaded (or created, when nothing is stored) once per process. A
     * launch does not replace the stored identity: when it is not usable (its sealing key is gone,
     * it does not authenticate, or it holds no usable key) this is `null`, nothing is written and
     * the record is left as it is; nothing is kept either, so the next call reads the store again,
     * and uses the identity should it open by then. Only [pair] replaces it. A new identity, or one
     * other than the identity that paired, drops the pairing record: the device does not know its
     * key. One that cannot be read now fails with [IOException] and stays, so a later call may read
     * it. Once the user unpaired, what is still stored is not loaded but discarded
     * ([UnpairedKey.discard]).
     */
    suspend fun identity(): IdentityLoad? =
        identityLock.withLock {
            identity?.let { return@withLock IdentityLoad(it, IdentityLoad.Origin.STORED) }
            unpaired.discard()
            AdbIdentity.loadStoredOrCreate(store, identityName)?.also(::loaded)
        }

    /** The identity for [pair]: the one loaded, or [loadOrSetAside]. */
    private suspend fun pairingIdentity(): AdbIdentity =
        identityLock.withLock {
            identity?.let { return@withLock it }
            unpaired.discard()
            loadOrSetAside(store, identityName).also(::loaded).identity
        }

    /**
     * For a process that starts: deletes the key that unpairing left ([UnpairedKey.deleteLeft]), if
     * any. Does nothing while a pairing, an unpairing or a launch is at the identity, as each of
     * those deletes or discards it itself, nor once an identity is loaded, which then is new. Reads
     * and writes the disk and calls the Keystore: not on the main thread.
     */
    fun deleteKeyLeft() =
        pairLock.ifFree {
            identityLock.ifFree { if (identity == null) unpaired.deleteLeft() }
        }

    /** Keeps [load] as this process's identity, once the record knows of it. Under [identityLock]. */
    private fun loaded(load: IdentityLoad) {
        record.identityLoaded(load.origin, load.identity.fingerprint)
        identity = load.identity
    }

    /** The port of Settings' open "Pair device with pairing code" dialog, by mDNS; null when none is announced. */
    suspend fun findPairingPort(): Int? =
        finder.findPorts(AdbService.PAIRING, PortSearchConfig.DEFAULT_MDNS_TIMEOUT_MS).firstOrNull()

    /**
     * Pairs with the dialog at [port] on this device; success records the pairing and the identity's
     * fingerprint. An identity that is not usable, or cannot be read now, is set aside and a new one
     * pairs.
     */
    suspend fun pair(
        port: Int,
        code: PairingCode,
    ): PairingResult =
        pairLock.withLock {
            val identity = pairingIdentity()
            pairAt(identity, AdbEndpoint(PortSearchConfig.LOOPBACK, port), code)
                .also { record.pairingEnded(it, identity.fingerprint) }
        }

    /**
     * Forgets the pairing, for when the user unpairs: the identity, in memory and stored, with what
     * sealed it ([AsideKeyStore.delete]), and the record ([AdbPairingRecord.forget]). Waits for a
     * pairing under way (adb's pairing timeout at most, 15 s) and forgets that one too; the next
     * pairing makes a new identity. `false` when the record did not reach the disk or some of the
     * stored key is still there: the rest is forgotten all the same. Launches must be stopped before
     * ([unpair]). Reads and writes the disk and calls the Keystore: not on the main thread.
     */
    suspend fun forget(): Boolean =
        pairLock.withLock {
            identityLock.withLock {
                identity = null
                val kept = record.forget()
                val deleted = unpaired.delete()
                kept && deleted
            }
        }

    /**
     * [pair] for the setup, whose code is [digits]: six ASCII digits, normalized from what the user
     * typed. Its outcome, [PairingOutcome.KEY_STORE_FAILED] when the identity to pair with could
     * not be stored. Only the outcome and the failure's classes are logged: never the code, the
     * port or the device's detail.
     */
    suspend fun pair(
        port: Int,
        digits: String,
    ): PairingOutcome {
        val outcome =
            try {
                outcomeOf(pair(port, PairingCode(digits)))
            } catch (unstored: IOException) {
                // Only the classes along the causes: the messages may come from the Keystore.
                Log.w(TAG, "cannot store the adb identity to pair: ${unstored.causeClasses()}")
                PairingOutcome.KEY_STORE_FAILED
            }
        Log.i(TAG, "pairing: $outcome")
        return outcome
    }

    /**
     * Connects to this device's adbd: cached port, mDNS, then the loopback scan. Caches nothing:
     * only a launch that hands off does ([connect]). `null` when the stored identity is not usable
     * ([identity]): nothing is searched.
     */
    suspend fun search(): PortSearchResult? =
        identity()?.let {
            val client = AdbClient(it.identity, ConscryptKeyExporter)
            AdbConnectPort(client, record.portCache, finder, scan()).connect().also(record::searchEnded)
        }

    override suspend fun connect(): HelperLauncher.Connection =
        when (val search = search()) {
            is PortSearchResult.Connected -> OpenSession(search.session, search.source, search.endpoint.port, record)
            is PortSearchResult.Failed -> HelperLauncher.Connection.Failed(search)
            null -> HelperLauncher.Connection.IdentityUnusable
        }

    private class OpenSession(
        private val session: AdbSession,
        override val source: PortSource,
        private val port: Int,
        private val record: AdbPairingRecord,
    ) : HelperLauncher.Connection.Open {
        override suspend fun run(
            command: AdbCommand,
            stdin: ByteArray,
        ): CommandResult = session.run(command, stdin)

        override fun ended(outcome: LaunchOutcome) = record.connectionEnded(port, outcome)

        override fun close() = session.close()
    }

    companion object {
        private const val PORT_RANGE_FILE = "/proc/sys/net/ipv4/ip_local_port_range"

        @Volatile
        private var instance: BuiltinAdb? = null

        /** The process-wide client. Its storage is opened when first used. */
        fun of(context: Context): BuiltinAdb =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        private fun create(app: Context): BuiltinAdb {
            val ephemeral = lazy { ephemeralPorts() }
            val identityFile = lazy { File(app.noBackupFilesDir, "adb/adbkey.sealed") }
            return BuiltinAdb(
                store = SealedFileKeyStore(identityFile, KeystoreKeyWrap()),
                record = pairingRecordOf(app),
                finder = NsdAdbServiceFinder.of(app),
                identityName = systemEntryName(),
                scan = { appScan(app, ephemeral.value) },
                wirelessDebugging = { WirelessDebuggingSetting.read(app.contentResolver) },
            )
        }

        /**
         * The kernel's ephemeral port range, where adbd's port comes from. Apps may not read it
         * (EACCES on Android 16); the scan then covers [LocalPortScan.FALLBACK_RANGE], which holds
         * Linux's default range.
         */
        private fun ephemeralPorts(): IntRange =
            LocalPortScan.parseRange(
                try {
                    File(PORT_RANGE_FILE).readText()
                } catch (unreadable: IOException) {
                    Log.i(TAG, "cannot read $PORT_RANGE_FILE ($unreadable); scanning ${LocalPortScan.FALLBACK_RANGE}")
                    null
                },
            )
    }
}

private const val TAG = "PhoneAgentBuiltinAdb"
private const val PAIRING_PREFS = "builtin_adb"

/** What the system lists this app as among its paired devices, for this phone's model. */
internal fun systemEntryName(): String = AdbIdentity.labelOf("phoneagent@${Build.MODEL}")

/**
 * For a pairing: the identity in [store]; or, when it is not usable or cannot be read now, a new
 * one named [name], with the old file set aside ([AsideKeyStore.setAside], which keeps only that
 * one). The user asked to pair, so an identity that may never be read again does not block it.
 */
private suspend fun loadOrSetAside(
    store: AsideKeyStore,
    name: String,
): IdentityLoad {
    val stored =
        try {
            AdbIdentity.loadStoredOrCreate(store, name)
        } catch (unreadable: IOException) {
            // Only the classes along the causes: the messages may come from the Keystore.
            val classes = unreadable.causeClasses()
            Log.w(TAG, "cannot read the adb identity ($classes); pairing sets it aside for a new one")
            null
        }
    if (stored != null) return stored
    store.setAside()
    return AdbIdentity.loadOrCreate(store, name)
}

/** Runs [block] holding this lock, unless it is held: then does nothing. */
private inline fun Mutex.ifFree(block: () -> Unit) {
    if (!tryLock()) return
    try {
        block()
    } finally {
        unlock()
    }
}

/**
 * The pairing record alone, as [BuiltinAdb] keeps it: for reading where no client is needed (the
 * setup screens), with no identity, key store or mDNS, on any release. Opens preferences on first use.
 */
internal fun pairingRecordOf(context: Context): AdbPairingRecord {
    val app = context.applicationContext
    return AdbPairingRecord(lazy { app.getSharedPreferences(PAIRING_PREFS, Context.MODE_PRIVATE) })
}

/**
 * The ports the open "Pair device with pairing code" dialog announces, and withdraws once it is
 * closed, while collected ([NsdAdbServiceFinder.ports]), from the process-wide finder: for the
 * setup, which may not name `core.adb`'s service types.
 */
internal fun pairingPorts(context: Context): Flow<PortChange> =
    NsdAdbServiceFinder.of(context).ports(AdbService.PAIRING)

/** `Settings.Global.ADB_WIFI_ENABLED`, which is not public: whether wireless debugging is on. */
internal object WirelessDebuggingSetting {
    /** The setting's name. */
    const val NAME: String = "adb_wifi_enabled"

    /** Where it changes, for a ContentObserver. */
    val uri: Uri get() = Settings.Global.getUriFor(NAME)

    /** Whether this process logged that it may not read the setting: the setup reads it at every change. */
    private val unreadableLogged = AtomicBoolean(false)

    /**
     * Calls [changed] with what [read] says at each change of the setting, on a binder thread, until
     * the result is closed; a change dispatched before that may still arrive. Where the system
     * refuses to [register] an observer, that is logged by the failure's class and nothing is watched.
     */
    fun watch(
        resolver: ContentResolver,
        register: (ContentObserver) -> Unit = { resolver.registerContentObserver(uri, false, it) },
        changed: (Boolean?) -> Unit,
    ): AutoCloseable {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) = changed(read(resolver))
            }
        try {
            register(observer)
        } catch (refused: SecurityException) {
            // Whoever watches does without: this runs as the process starts, which must go on.
            Log.w(TAG, "cannot watch $NAME: ${refused.javaClass.name}")
        }
        return AutoCloseable { resolver.unregisterContentObserver(observer) }
    }

    /** Whether it is on; `null` when unset or when this app may not read it. */
    fun read(resolver: ContentResolver): Boolean? =
        read(unreadableLogged) { Settings.Global.getInt(resolver, NAME, -1) }

    /**
     * [value], the setting or -1 when unset, as on or off; `null` when unset or when this app may
     * not read it. That is logged only when it sets [logged], by the failure's class.
     */
    internal fun read(
        logged: AtomicBoolean,
        value: () -> Int,
    ): Boolean? =
        try {
            value().takeIf { it >= 0 }?.let { it == 1 }
        } catch (notReadable: SecurityException) {
            // Apps cannot read every global setting on every release; then try anyway.
            if (logged.compareAndSet(false, true)) Log.i(TAG, "cannot read $NAME: ${notReadable.javaClass.name}")
            null
        }
}

/**
 * The scan [BuiltinAdb.search] ends with: [range] on loopback only, so no probe leaves the device
 * (ADR 2026-11-03-adb-trust-model), skipping [ownPorts], the ports this app listens on (read once
 * per scan).
 */
internal fun loopbackScan(
    range: IntRange,
    ownPorts: () -> Set<Int> = { emptySet() },
): LocalPortScan = LocalPortScan({ listOf(PortSearchConfig.LOOPBACK) }, range, ownPorts = ownPorts)

/**
 * The app's [loopbackScan] of [range]: it skips the port the MCP server listens on
 * ([ToolServerHub.ownPorts]).
 */
internal fun appScan(
    app: Context,
    range: IntRange,
): LocalPortScan = loopbackScan(range) { ToolServerHub.of(app).ownPorts() }
