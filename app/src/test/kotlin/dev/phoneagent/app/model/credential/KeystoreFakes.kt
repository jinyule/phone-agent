package dev.phoneagent.app.model.credential

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * An [android.security.KeyStoreException] with the Keystore's internal response code [name]
 * (`SYSTEM_ERROR`, `VALUE_CORRUPTED`…), as the Keystore's provider wraps it. Both the constructor
 * and the codes are hidden, hence the reflection.
 */
internal fun keystoreError(name: String): Throwable {
    val code = Class.forName("android.system.keystore2.ResponseCode").getField(name).getInt(null)
    return android.security.KeyStoreException::class.java
        .getConstructor(Int::class.javaPrimitiveType, String::class.java)
        .newInstance(code, "synthetic keystore error")
}

/**
 * [KeySlot] with a software AES key, standing in for the Android Keystore on the JVM. [key] runs
 * [onLookup] first, then throws [lookupFailure] if set, then answers [current]. [creates] counts
 * the keys made.
 */
internal class SoftwareSlot : KeySlot {
    @Volatile
    var current: SecretKey? = null

    @Volatile
    var lookupFailure: Exception? = null

    @Volatile
    var onLookup: () -> Unit = {}

    @Volatile
    var creates: Int = 0
        private set

    override fun key(): SecretKey? {
        onLookup()
        lookupFailure?.let { throw it }
        return current
    }

    @Synchronized
    override fun create(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also {
            current = it
            creates++
        }

    override fun delete() {
        current = null
    }
}
