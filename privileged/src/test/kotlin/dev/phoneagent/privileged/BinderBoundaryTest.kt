package dev.phoneagent.privileged

import android.content.Intent
import android.os.IBinder
import android.os.Parcel
import dev.phoneagent.privileged.cap.FakeCapabilities
import dev.phoneagent.privileged.cap.NoCapabilities
import dev.phoneagent.privileged.helper.PrivilegedCore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBinder

/** What the app sees, through the generated Proxy, when a capability fails in a way nobody planned for. */
@RunWith(RobolectricTestRunner::class)
class BinderBoundaryTest {
    private val caps = FakeCapabilities()
    private var shutdowns = 0
    private val helper = PrivilegedCore(APP_UID, caps) { shutdowns++ }
    private val wire = OverTheWire(helper)
    private val core = IPrivilegedCore.Stub.asInterface(wire)

    init {
        ShadowBinder.setCallingUid(APP_UID)
    }

    @After
    fun resetCaller() {
        ShadowBinder.reset()
    }

    /** Calls whose zero means success (a display id, OK, GRANTED, DONE) or whose null means "nothing". */
    private val calls: List<Pair<String, () -> Any?>> =
        listOf(
            "createDisplay" to { core.createDisplay(null, 1_080, 2_340, 440) },
            "startActivity" to { core.startActivity(2, Intent(Intent.ACTION_MAIN), 0, false) },
            "topTask" to { core.topTask(2) },
            "taskOnTop" to { core.taskOnTop(2) },
            "grantSelf" to { core.grantSelf("android.permission.WRITE_SECURE_SETTINGS") },
            "setAudioMuted" to { core.setAudioMuted("com.example", true) },
            "probe" to { core.probe() },
        )

    private fun assertArrivesAsFailure(cause: Exception) {
        caps.unexpected = cause
        for ((name, call) in calls) {
            val error = assertThrows(name, IllegalStateException::class.java) { call() }
            val message = error.message.orEmpty()
            assertTrue("$name names the cause: $message", message.contains(cause.javaClass.simpleName))
        }
        assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), wire.uncaught)
    }

    @Test
    fun anExceptionTheWireCannotCarryArrivesAsIllegalState() {
        assertArrivesAsFailure(ClassCastException("java.lang.String cannot be cast to java.lang.Integer"))
    }

    @Test
    fun aCheckedExceptionThatEscapesACapabilityArrivesAsIllegalState() {
        assertArrivesAsFailure(java.io.IOException("pipe closed"))
    }

    @Test
    fun exceptionsTheWireCarriesArriveUnchanged() {
        caps.unexpected = IllegalArgumentException("bad size")
        val error = assertThrows(IllegalArgumentException::class.java) { core.createDisplay(null, 1, 1, 1) }
        assertEquals("bad size", error.message)

        val none = IPrivilegedCore.Stub.asInterface(OverTheWire(PrivilegedCore(APP_UID, NoCapabilities("gone")) {}))
        val missing = assertThrows(UnsupportedOperationException::class.java) { none.probe() }
        assertTrue(missing.message, PrivilegedError.isNotImplemented(missing))
    }

    @Test
    fun otherCallersStillGetSecurityException() {
        ShadowBinder.setCallingUid(OTHER_UID)
        for ((name, call) in calls) {
            assertThrows(name, SecurityException::class.java) { call() }
        }
        assertEquals("the guard runs before any capability", emptyList<String>(), caps.calls)
    }

    /**
     * Sends [code] straight to the helper's Binder with the interface token and no arguments, as
     * the caller set on [ShadowBinder]; a call let through reaches its method.
     */
    private fun transact(code: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IPrivilegedCore.DESCRIPTOR)
            helper.transact(code, data, reply, 0)
            reply.setDataPosition(0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun anotherCallerIsRefusedOnEveryTransactionCodeUpToTheLastMethodsBeforeAnything() {
        val codes =
            IPrivilegedCore.Stub::class.java.declaredFields
                .filter { !it.isSynthetic && it.name.startsWith(TRANSACTION) }
                .associate { it.name.removePrefix(TRANSACTION) to it.getInt(null) }
        val methods =
            IPrivilegedCore::class.java.declaredMethods
                .filterNot { it.isSynthetic }
                .map { it.name }
                .toSet()
        ShadowBinder.setCallingUid(OTHER_UID)

        val answers =
            (IBinder.FIRST_CALL_TRANSACTION..codes.values.max()).associateWith { code ->
                runCatching { transact(code) }.fold({ "answered" }, { "${it.javaClass.simpleName}: ${it.message}" })
            }

        assertEquals("a code for each method", methods, codes.keys)
        val refused = "SecurityException: uid $OTHER_UID may not call the PhoneAgent helper"
        assertEquals(answers.mapValues { refused }, answers)
        assertEquals("the guard runs before any capability", emptyList<String>(), caps.calls)
        assertEquals("nor shuts the helper down", 0, shutdowns)
    }

    private companion object {
        const val APP_UID = 10_214
        const val OTHER_UID = 10_999

        /** The prefix of the generated Stub's transaction codes, one per method. */
        const val TRANSACTION = "TRANSACTION_"
    }
}
