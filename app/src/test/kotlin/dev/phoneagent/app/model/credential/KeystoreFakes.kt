package dev.phoneagent.app.model.credential

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * An [android.security.KeyStoreException] with the Keystore's internal response code [name]
 * (`SYSTEM_ERROR`, `VALUE_CORRUPTED`…), as the Keystore's provider wraps it. Both the constructor
 * and the codes are hidden, hence the reflection.
 */
internal fun keystoreError(name: String): Throwable =
    keystoreError(Class.forName("android.system.keystore2.ResponseCode").getField(name).getInt(null))

/** An [android.security.KeyStoreException] with the internal [code]: a negative one is KeyMint's. */
internal fun keystoreError(code: Int): Throwable =
    android.security.KeyStoreException::class.java
        .getConstructor(Int::class.javaPrimitiveType, String::class.java)
        .newInstance(code, "synthetic keystore error")

/**
 * [KeySlot] with a software AES key, standing in for the Android Keystore on the JVM. [key] throws
 * [lookupFailure] if set, else reads [current], runs [afterLookup] and answers what it read.
 * [create] runs [beforeCreate] first, [delete] runs [beforeDelete] first. [creates] counts the keys
 * made.
 */
internal class SoftwareSlot : KeySlot {
    @Volatile
    var current: SecretKey? = null

    @Volatile
    var lookupFailure: Exception? = null

    @Volatile
    var afterLookup: () -> Unit = {}

    @Volatile
    var beforeCreate: () -> Unit = {}

    @Volatile
    var beforeDelete: () -> Unit = {}

    @Volatile
    var creates: Int = 0
        private set

    override fun key(): SecretKey? {
        lookupFailure?.let { throw it }
        val answer = current
        afterLookup()
        return answer
    }

    override fun create(): SecretKey {
        beforeCreate()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        synchronized(this) {
            current = key
            creates++
        }
        return key
    }

    override fun delete() {
        beforeDelete()
        current = null
    }
}

/** [KeystoreCipher.sealedRecords] for a key that has sealed nothing yet. */
internal val NO_RECORDS: () -> Boolean = { false }
