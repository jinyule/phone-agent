package dev.phoneagent.app.server

import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.protocol.http.TokenDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.SecureRandom
import kotlin.io.encoding.Base64

/**
 * The MCP server's settings and its token's digest, with their current [state].
 *
 * - The settings are JSON in `filesDir/toolserver/settings.json`; no file means the defaults.
 * - The digest is `noBackupFilesDir/toolserver/token.sha256`: the token's SHA-256 in 64 lowercase
 *   hex digits. The token itself is never stored: the computer brings it with every request, and
 *   the server checks it by its digest ([TokenDigest]).
 *
 * Files are replaced atomically ([writeAtomically]); a write that fails throws [IOException] and
 * leaves [state] as it was, and the file too unless only the last sync failed. The methods do their
 * file IO on the calling thread, one at a time, and publish what they read or wrote before they
 * return.
 *
 * Making it does no disk I/O, so it may be made on the main thread: [filesDir] and [noBackupDir]
 * are resolved by the first method that reads or writes a file, on its thread (getting either
 * directory from a Context creates it when missing).
 */
internal class ToolServerStore(
    filesDir: Lazy<File>,
    noBackupDir: Lazy<File>,
    private val random: SecureRandom = SecureRandom(),
) {
    /** A store in directories that are already known. */
    constructor(
        filesDir: File,
        noBackupDir: File,
        random: SecureRandom = SecureRandom(),
    ) : this(lazyOf(filesDir), lazyOf(noBackupDir), random)

    private val settingsFile by lazy { File(filesDir.value, SETTINGS_PATH) }
    private val digestFile by lazy { File(noBackupDir.value, DIGEST_PATH) }
    private val current = MutableStateFlow<ToolServerState>(ToolServerState.Loading)
    private var pairings = 0L
    private var switchOffs = 0L

    /** The files as last read or written; [ToolServerState.Loading] until the first method call. */
    val state: StateFlow<ToolServerState> = current.asStateFlow()

    /** Reads both files again. */
    @Synchronized
    fun load(): ToolServerState.Loaded = publish(readSettings(), readPairing())

    /**
     * Replaces the settings with [settings], also when the file was broken: saving the defaults is
     * how the page resets it. Saving them with the server off counts as turning it off
     * ([ToolServerState.Loaded.switchOffs]).
     */
    @Synchronized
    fun save(settings: ToolServerSettings) {
        val pairing = loaded().pairing
        writeAtomically(settingsFile, JSON.encodeToString(serializer<ToolServerSettings>(), settings).toByteArray())
        if (!settings.enabled) switchOffs++
        publish(settings, pairing)
    }

    /**
     * Saves the settings [change] makes of the current ones, read first if they were not, or of the
     * defaults when they cannot be read. Throws the [IOException] the write failed with, changing
     * nothing.
     */
    @Synchronized
    fun update(change: (ToolServerSettings) -> ToolServerSettings) {
        save(change(loaded().settings ?: ToolServerSettings()))
    }

    /**
     * Pairs the token whose SHA-256 is [digest] (64 lowercase hex digits), in place of any other.
     * Throws [IllegalArgumentException] for anything else, changing nothing. Pairing again with the
     * same digest is a change too ([Pairing.Paired.generation]).
     */
    @Synchronized
    fun pair(digest: String) {
        require(wellFormedDigest(digest)) { "a token's digest is $DIGEST_CHARS lowercase hex digits" }
        val settings = loaded().settings
        writeAtomically(digestFile, digest.toByteArray(Charsets.US_ASCII))
        publish(settings, Pairing.Paired(digest, ++pairings))
    }

    /** Forgets the token: the server stops listening until a computer is paired again. */
    @Synchronized
    fun unpair() {
        val settings = loaded().settings
        if (!digestFile.delete() && digestFile.exists()) throw IOException("cannot delete the token's digest")
        publish(settings, Pairing.None)
    }

    /**
     * A new token made on the phone: [TokenDigest.TOKEN_LENGTH] base64url characters from 32 random
     * bytes. Its digest is [pair]ed; the token is returned to be shown once, and kept nowhere.
     */
    @Synchronized
    fun newToken(): String {
        val token = TOKEN_ENCODING.encode(ByteArray(TOKEN_BYTES).also(random::nextBytes))
        pair(TokenDigest.digestOf(token).toHexString())
        return token
    }

    private fun loaded(): ToolServerState.Loaded = current.value as? ToolServerState.Loaded ?: load()

    private fun publish(
        settings: ToolServerSettings?,
        pairing: Pairing,
    ): ToolServerState.Loaded = ToolServerState.Loaded(settings, pairing, switchOffs).also { current.value = it }

    /** The settings on disk: the defaults when there is no file, `null` when it cannot be used. */
    private fun readSettings(): ToolServerSettings? {
        val text = read(settingsFile) ?: return ToolServerSettings()
        return try {
            text.getOrNull()?.let { JSON.decodeFromString(serializer<ToolServerSettings>(), it) }
        } catch (ignoredInvalid: IllegalArgumentException) {
            // Not JSON, not the settings' shape, or a value the settings refuse (SerializationException is one).
            null
        }
    }

    private fun readPairing(): Pairing {
        val text = read(digestFile) ?: return Pairing.None
        val digest = text.getOrNull()
        return if (digest != null && wellFormedDigest(digest)) Pairing.Paired(digest, ++pairings) else Pairing.Broken
    }

    /**
     * [file]'s text; `null` when there is no file, a failure when it is there but cannot be read
     * (no permission, a directory in its place): which one comes from the open itself.
     */
    private fun read(file: File): Result<String>? =
        try {
            Result.success(String(Files.readAllBytes(file.toPath()), Charsets.UTF_8))
        } catch (ignoredNoFile: NoSuchFileException) {
            // The open found no file: never saved, or unpaired.
            null
        } catch (e: IOException) {
            // It is there but cannot be read.
            Result.failure(e)
        }
}

/** What [ToolServerStore] has read or written. */
internal sealed interface ToolServerState {
    /** Not read yet. */
    data object Loading : ToolServerState

    /**
     * The files' content.
     *
     * @property settings the settings; `null` while the file cannot be used (unreadable, not JSON,
     *   a value out of range): the server does not run until they are saved again.
     * @property pairing the token's digest.
     * @property switchOffs counts the saves of settings with the server off since the store was
     *   made (kept in memory only), so turning it off and on again is a change too, whatever else
     *   was saved meanwhile: whatever was kept for the server before is let go.
     */
    data class Loaded(
        val settings: ToolServerSettings?,
        val pairing: Pairing,
        val switchOffs: Long = 0,
    ) : ToolServerState
}

/** Whether a computer is paired: the server listens only while one is. */
internal sealed interface Pairing {
    /** No digest. */
    data object None : Pairing

    /** The digest file cannot be read or is not a digest: as [None] until paired again. */
    data object Broken : Pairing

    /**
     * A token's digest.
     *
     * @property digest its 64 lowercase hex digits.
     * @property generation counts the store's reads and writes of a digest, so pairing again with the
     *   same one is a change too: whatever was connected with the old pairing is let go.
     */
    data class Paired(
        val digest: String,
        val generation: Long,
    ) : Pairing {
        /** Checks tokens against [digest]. */
        fun verifier(): TokenDigest = TokenDigest(digest.hexToByteArray())
    }
}

private fun wellFormedDigest(digest: String): Boolean =
    digest.length == DIGEST_CHARS && digest.all { it in '0'..'9' || it in 'a'..'f' }

private val JSON = Json { encodeDefaults = true }
private val TOKEN_ENCODING = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
private const val TOKEN_BYTES = 32
private const val DIGEST_CHARS = 64
private const val SETTINGS_PATH = "toolserver/settings.json"
private const val DIGEST_PATH = "toolserver/token.sha256"
