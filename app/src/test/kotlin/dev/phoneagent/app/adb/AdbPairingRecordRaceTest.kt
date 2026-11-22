package dev.phoneagent.app.adb

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.core.adb.AdbEndpoint
import dev.phoneagent.core.adb.ConnectFailure
import dev.phoneagent.core.adb.ConnectResult
import dev.phoneagent.core.adb.IdentityLoad
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.core.adb.PortSearchResult
import dev.phoneagent.core.adb.PortSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Two records on the same preferences, each changing them on its own thread: the first stops right
 * after reading what it is about to change, and goes on only once the second either read it too,
 * finished, or waits inside the record. A change that the second makes meanwhile must not be lost.
 */
@RunWith(RobolectricTestRunner::class)
class AdbPairingRecordRaceTest {
    private val prefs =
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(
            "test_builtin_adb_race",
            Context.MODE_PRIVATE,
        )

    private val refused =
        PortSearchResult.Failed(
            ConnectResult.Failed(ConnectFailure.UNAUTHORIZED, "x"),
            listOf(AdbEndpoint("127.0.0.1", 5)),
            null,
        )

    @Test
    fun `two refusals at once count twice`() {
        race("refusals", { it.searchEnded(refused) }, { it.searchEnded(refused) })
        assertEquals(2, AdbPairingRecord(prefs).refusals)
    }

    @Test
    fun `a connection or a pairing that clears the refusals is not undone by a refusal counted at once`() {
        val clears: Map<String, (AdbPairingRecord) -> Unit> =
            mapOf(
                "connection" to { it.connectionEnded(PORT, LaunchOutcome.Launched(1, PortSource.MDNS)) },
                "pairing" to { it.pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), KEY) },
            )
        val left =
            clears.mapValues { (_, clear) ->
                prefs.edit().clear().commit()
                AdbPairingRecord(prefs).searchEnded(refused)
                race("refusals", { it.searchEnded(refused) }, clear)
                AdbPairingRecord(prefs).refusals
            }
        assertEquals(mapOf("connection" to 0, "pairing" to 0), left)
    }

    @Test
    fun `a pairing that succeeds while a replaced identity drops the old one stays`() {
        AdbPairingRecord(prefs).pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), KEY)
        race(
            "paired",
            { it.identityLoaded(IdentityLoad.Origin.REPLACED, OTHER_KEY) },
            { it.pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), OTHER_KEY) },
        )
        assertTrue(AdbPairingRecord(prefs).isPaired)
    }

    /**
     * Runs [first] and then [second], each on its own record and thread; [first] stops at its first
     * read of [key] until [second] read [key] too, finished, or waits inside the record.
     */
    private fun race(
        key: String,
        first: (AdbPairingRecord) -> Unit,
        second: (AdbPairingRecord) -> Unit,
    ) {
        val gate = Gate(prefs, key)
        val failed = AtomicReference<Throwable>()
        val one = guarded(failed) { first(AdbPairingRecord(gate)) }
        assertTrue("the first read $key", gate.firstRead.await(HANG_S, TimeUnit.SECONDS))
        val two = guarded(failed) { second(AdbPairingRecord(gate)) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_S)
        while (two.isAlive && gate.reads.get() < 2 && !two.waitsInRecord()) {
            assertTrue("the second neither read, finished nor waits", System.nanoTime() < deadline)
            Thread.onSpinWait()
        }
        gate.release.countDown()
        one.join(TimeUnit.SECONDS.toMillis(HANG_S))
        two.join(TimeUnit.SECONDS.toMillis(HANG_S))
        assertFalse("still running", one.isAlive || two.isAlive)
        assertNull(failed.get())
    }

    private fun guarded(
        failed: AtomicReference<Throwable>,
        run: () -> Unit,
    ): Thread =
        thread {
            try {
                run()
            } catch (broken: Throwable) {
                // Reported by race() on the test's thread, where JUnit sees it.
                failed.compareAndSet(null, broken)
            }
        }

    /**
     * Whether this thread is parked or blocked by a record itself: the first frame outside the JDK
     * is the record's. Waiting inside the preferences (their own lock) or Robolectric does not count.
     */
    private fun Thread.waitsInRecord(): Boolean =
        (state == Thread.State.WAITING || state == Thread.State.BLOCKED) &&
            stackTrace.firstOrNull { frame -> JDK.none { frame.className.startsWith(it) } }?.className ==
            AdbPairingRecord::class.java.name

    /** [prefs] whose first read of [key] waits for [release]; counts the reads of [key]. */
    private class Gate(
        private val prefs: SharedPreferences,
        private val key: String,
    ) : SharedPreferences by prefs {
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = prefs.getInt(key, defValue).also { read(key) }

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = prefs.getBoolean(key, defValue).also { read(key) }

        private fun read(read: String?) {
            if (read != key || reads.incrementAndGet() != 1) return
            firstRead.countDown()
            check(release.await(HANG_S, TimeUnit.SECONDS)) { "never released" }
        }
    }

    private companion object {
        const val PORT = 37_001
        const val KEY = "fingerprint-a"
        const val OTHER_KEY = "fingerprint-b"

        /** Only ends a run that hangs: each wait returns as soon as what it waits for happens. */
        const val HANG_S = 120L
        val JDK = listOf("java.", "jdk.", "sun.")
    }
}
