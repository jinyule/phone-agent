package dev.phoneagent.app.setup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.WatchedPrefs
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The user takes the agreement to the automatic steps back: [AutoSetup.withdraw]. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WithdrawTest {
    private val helper = FakeHelperPort()
    private val service = MutableStateFlow<Any?>(null)
    private var held = false

    /** What the automatic steps did, in order: `grant <pid>`, `switch`, `repair`, `launches <on>`. */
    private val done = mutableListOf<String>()

    private class Note : AgreementNote {
        var agreed = true

        override fun read(): Boolean = agreed

        override fun write(agreed: Boolean): Boolean {
            this.agreed = agreed
            return true
        }
    }

    private val note = Note()
    private var granting: () -> Int = { GrantResult.FAILED }
    private var switching: () -> SwitchResult = { SwitchResult.ON }
    private var repairing: suspend () -> RepairResult = { RepairResult.REPAIRED }

    /** Whether the launches go on, and what ending those under way takes. */
    private var on = true
    private var ending: suspend () -> Unit = {}

    private fun TestScope.autoSetup(): AutoSetup =
        AutoSetup(
            note = note,
            helper = lazyOf(helper),
            held = { held },
            grantOf = { connected ->
                SelfGrant {
                    done += "grant ${connected.pid}"
                    granting()
                }
            },
            switch = {
                done += "switch"
                switching()
            },
            repair = {
                done += "repair"
                repairing()
            },
            unlocked = { true },
            budget = noRepairLimit(),
            probeScreens = {},
            launches =
                object : AutoLaunches {
                    override suspend fun stop(noted: (saved: Boolean) -> Unit) {
                        done += "launches false"
                        noted(true)
                        ending()
                        on = false
                    }

                    override fun resume() {
                        done += "launches true"
                        on = true
                    }
                },
            service = service,
            connectTimeoutMs = CONNECT_MS,
            scope = backgroundScope,
        )

    @Test
    fun `withdrawn, it is noted, the launches stop, and nothing is granted, turned on or repaired any more`() =
        runTest {
            val auto = autoSetup()
            auto.start()
            runCurrent()
            auto.actions.withdraw()
            runCurrent()
            assertFalse(note.agreed)
            assertFalse(auto.state.value.agreed)
            assertEquals(listOf("launches false"), done)
            done.clear()
            // Another helper, a stuck service, and probing again: each would have had it act.
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            auto.reprobe()
            runCurrent()
            held = true
            auto.repairStuck()
            runCurrent()
            advanceTimeBy(CONNECT_MS + 1)
            assertEquals(emptyList<String>(), done)
        }

    @Test
    fun `agreeing again lets the launches go on, and the steps are done as before`() =
        runTest {
            val auto = autoSetup()
            auto.withdraw()
            runCurrent()
            helper.set(FakeHelperPort.connected(PID))
            auto.agree()
            runCurrent()
            assertTrue(note.agreed)
            assertEquals(listOf("launches false", "launches true", "grant $PID"), done)
        }

    @Test
    fun `a grant answered once the user withdrew turns nothing on`() =
        runTest {
            lateinit var auto: AutoSetup
            granting = {
                auto.withdraw()
                runCurrent()
                held = true
                GrantResult.GRANTED
            }
            auto = autoSetup()
            helper.set(FakeHelperPort.connected(PID))
            auto.start()
            runCurrent()
            assertEquals(listOf("grant $PID", "launches false"), done)
        }

    @Test
    fun `a write refused once the user withdrew asks the helper for the permission no more`() =
        runTest {
            lateinit var auto: AutoSetup
            held = true
            switching = {
                auto.withdraw()
                runCurrent()
                SwitchResult.REFUSED
            }
            auto = autoSetup()
            helper.set(FakeHelperPort.connected(PID))
            auto.agree()
            runCurrent()
            assertEquals(listOf("launches true", "switch", "launches false"), done)
            assertEquals(SwitchStage.REFUSED, auto.state.value.accessibility)
        }

    @Test
    fun `a repair under way as the user withdraws goes on to its end, and is the last`() =
        runTest {
            held = true
            val back = CompletableDeferred<RepairResult>()
            repairing = { back.await() }
            val auto = autoSetup()
            val repair = auto.repairStuck()
            runCurrent()
            auto.withdraw()
            runCurrent()
            assertTrue("not cut short", repair.isActive)
            assertEquals(RepairStage.REPAIRING, auto.state.value.repair)
            back.complete(RepairResult.REPAIRED)
            runCurrent()
            assertEquals(RepairStage.REPAIRED, auto.state.value.repair)
            auto.repairStuck()
            runCurrent()
            assertEquals(listOf("repair", "launches false"), done)
        }

    @Test
    fun `agreeing while the launches still stop waits for that, so they end up on`() =
        runTest {
            val stopped = CompletableDeferred<Unit>()
            ending = { stopped.await() }
            val auto = autoSetup()
            auto.withdraw()
            runCurrent()
            assertFalse("withdrawn at once", auto.state.value.agreed)
            auto.agree()
            runCurrent()
            stopped.complete(Unit)
            runCurrent()
            assertTrue(on)
            assertTrue(auto.state.value.agreed)
            assertEquals(listOf("launches false", "launches true"), done)
        }

    @Test
    fun `the agreement is kept in the setup's preferences, and taking it back too`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val kept = { PrefsAgreementNote(app).read() }
        val rows =
            listOf(null, true, false, true).map { said ->
                said?.let { PrefsAgreementNote(app).write(it) }
                Triple("$said", kept(), said ?: false)
            }
        assertRows(rows)
        // Taken back, it is on the disk as the write returns: the process may end right after.
        val watched = WatchedPrefs(setupPrefs(app))
        val context =
            object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String?,
                    mode: Int,
                ): SharedPreferences = watched
            }
        PrefsAgreementNote(context).write(false)
        assertEquals(listOf("commit"), watched.writes)
    }

    private companion object {
        const val PID = 4_000
        const val CONNECT_MS = 1_000L
    }
}
