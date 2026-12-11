package dev.phoneagent.app.model.credential

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which NullPointerExceptions, by stack and API version, are a Keystore service that is not registered. */
class KeystoreServiceMissingTest {
    @Test
    fun onlyTheFrameworksOwnServiceCallOnTopAndOnlyOnItsOwnApisIsAMissingService() {
        val cells = STACKS.keys.flatMap { name -> SDKS.map { sdk -> name to sdk } }

        val recognized = cells.associate { (name, sdk) -> "$sdk $name" to isServiceMissing(STACKS.getValue(name), sdk) }

        // Every cell compared at once, so a failure lists each one that differs.
        assertEquals(cells.associate { (name, sdk) -> "$sdk $name" to (name in RECOGNIZED.getValue(sdk)) }, recognized)
    }
}

private const val KEYSTORE1 = "android.security.KeyStore"
private const val KEYSTORE2 = "android.security.KeyStore2"
private const val CALLEE = "com.example.Callee"

private val KEYSTORE1_TOPS = setOf("KeyStore.contains", "KeyStore.delete2", "KeyStore.begin")

/** API 30 and earlier: `KeyStore`'s own service calls; 31 to 34: `KeyStore2`'s lookup; later: none. */
private val RECOGNIZED: Map<Int, Set<String>> =
    mapOf(
        29 to KEYSTORE1_TOPS,
        30 to KEYSTORE1_TOPS,
        31 to setOf("KeyStore2.getService"),
        33 to setOf("KeyStore2.getService"),
        34 to setOf("KeyStore2.getService"),
        35 to emptySet(),
        36 to emptySet(),
    )

private val SDKS = RECOGNIZED.keys

/** Stacks by name, top frame first. */
private val STACKS: Map<String, Array<StackTraceElement>> =
    mapOf(
        "KeyStore.contains" to stack(KEYSTORE1 to "contains"),
        "KeyStore.delete2" to stack(KEYSTORE1 to "delete2"),
        "KeyStore.begin" to stack(KEYSTORE1 to "begin"),
        "KeyStore2.getService" to stack(KEYSTORE2 to "getService"),
        // The framework's other methods.
        "KeyStore.generateKeyInternal" to stack(KEYSTORE1 to "generateKeyInternal"),
        "KeyStore.get" to stack(KEYSTORE1 to "get"),
        "KeyStore2.getKeyEntry" to stack(KEYSTORE2 to "getKeyEntry"),
        // A service call further down: something it called threw.
        "under KeyStore.contains" to stack(CALLEE to "contains", KEYSTORE1 to "contains"),
        "under KeyStore.delete2" to stack(CALLEE to "run", KEYSTORE1 to "delete2"),
        "under KeyStore.begin" to stack(CALLEE to "run", KEYSTORE1 to "begin"),
        "under KeyStore2.getService" to stack(CALLEE to "getService", KEYSTORE2 to "getService"),
        // Another class's method of the same name.
        "String.contains" to stack("java.lang.String" to "contains"),
        "X.delete2" to stack("com.example.X" to "delete2"),
        "X.begin" to stack("com.example.X" to "begin"),
        "X.getService" to stack("com.example.X" to "getService"),
        "no frames" to stack(),
    )

private fun stack(vararg frames: Pair<String, String>): Array<StackTraceElement> =
    frames.map { (className, method) -> StackTraceElement(className, method, "Synthetic.java", 1) }.toTypedArray()
