package dev.phoneagent.app.adb

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/**
 * What [store] still holds of the key the user unpaired, as [record] says they did: it is never
 * loaded again. [BuiltinAdb]'s, which calls all but [left] holding its lock on the identity.
 */
internal class UnpairedKey(
    private val store: AsideKeyStore,
    private val record: AdbPairingRecord,
) {
    private val some by lazy { MutableStateFlow(isUnpaired && store.holdsAny()) }

    /**
     * Whether some of that key is still stored; of no meaning once [record] says anything else than
     * unpaired. Read from the disk first, so the next process says so too; then as each deletion
     * left it, so a new key that has not paired yet does not count. The first read reads the disk.
     */
    val left: StateFlow<Boolean> get() = some.asStateFlow()

    /** Whether the user unpaired, and has not paired since. */
    private val isUnpaired: Boolean get() = record.notPaired == NotPairedReason.USER_UNPAIRED

    /** Deletes the stored key ([AsideKeyStore.delete]); `false`, logged, when some of it is still there. */
    fun delete(): Boolean {
        val deleted =
            try {
                store.delete()
                true
            } catch (kept: IOException) {
                // Only the classes along the causes: the messages may come from the Keystore.
                Log.w(TAG, "cannot delete the stored adb identity: ${kept.causeClasses()}")
                false
            }
        some.value = store.holdsAny()
        return deleted
    }

    /** As the app starts: deletes what is left, if any. No key made since may be stored. */
    fun deleteLeft() {
        if (isUnpaired && store.holdsAny()) delete()
    }

    /**
     * Before an identity is loaded: once the user unpaired, what is stored is from before, as
     * unpairing could not delete it or did not come to it. One that cannot be deleted is set aside
     * ([AsideKeyStore.setAside]), and one that cannot be moved either fails with [IOException].
     */
    fun discard() {
        if (isUnpaired && !delete()) store.setAside()
    }

    private companion object {
        const val TAG = "PhoneAgentBuiltinAdb"
    }
}

/**
 * Whether some of the key the user unpaired is still stored ([BuiltinAdb.keyLeft]), from the
 * process-wide client; never on a release without one. The first read of its value reads the disk.
 */
internal fun keyLeftOf(context: Context): StateFlow<Boolean> =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) MutableStateFlow(false) else BuiltinAdb.of(context).keyLeft
