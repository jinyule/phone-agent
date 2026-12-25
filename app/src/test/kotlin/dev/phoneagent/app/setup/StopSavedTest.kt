package dev.phoneagent.app.setup

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.AdbPairingRecord
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.pairingRecordOf
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * Whether the user's stop of the automatic steps ([AutoSetup.withdraw]) reached the disk: it is two
 * writes, and a process after this one knows only what they left there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StopSavedTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefsDir = File(app.dataDir, "shared_prefs")

    /** How many copies [nextProcess] made: a file read before is kept in memory. */
    private var copies = 0

    /** What was done, in order, and whether the automatic steps were still on then. */
    private val done = mutableListOf<String>()

    /** An agreement, and launches, whose writes reach the disk or not as told. */
    private class Told(
        val note: AgreementNote,
        val launches: AutoLaunches,
    )

    private fun told(
        launchesSaved: Boolean = true,
        agreementSaved: Boolean = true,
        at: (String) -> Unit = {},
    ) = Told(
        object : AgreementNote {
            override fun read(): Boolean = true

            override fun write(agreed: Boolean): Boolean {
                at("agreed $agreed")
                return agreementSaved
            }
        },
        object : AutoLaunches {
            override suspend fun stop(noted: (saved: Boolean) -> Unit) {
                at("launches stopped")
                noted(launchesSaved)
                at("the last one ended")
            }

            override fun resume() = at("launches go on")
        },
    )

    /** What the app itself keeps. */
    private fun real() =
        Told(
            PrefsAgreementNote(app),
            object : AutoLaunches {
                override suspend fun stop(noted: (saved: Boolean) -> Unit) = HelperAutoLaunch.stopLaunches(app, noted)

                override fun resume() = Unit
            },
        )

    private fun TestScope.autoSetup(told: Told): AutoSetup =
        AutoSetup(
            note = told.note,
            helper = lazyOf(FakeHelperPort()),
            held = { false },
            grantOf = { SelfGrant { GrantResult.FAILED } },
            switch = { SwitchResult.ON },
            repair = { RepairResult.REPAIRED },
            unlocked = { true },
            budget = noRepairLimit(),
            probeScreens = {},
            launches = told.launches,
            service = MutableStateFlow(null),
            connectTimeoutMs = 1_000,
            scope = backgroundScope,
        )

    /** Paired and agreed, on the disk. */
    private fun agreed() {
        pairingRecordOf(app).pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), "fingerprint")
        PrefsAgreementNote(app).write(true)
        for (name in listOf(RECORD, SETUP)) {
            app
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .putInt("flushed", 1)
                .commit()
        }
    }

    /** Does [block] while no preferences file can be written, as with a full disk. */
    private fun <T> withoutDisk(block: () -> T): T {
        check(prefsDir.setWritable(false))
        return try {
            block()
        } finally {
            prefsDir.setWritable(true)
        }
    }

    /** The preferences [name] as a process that starts now reads them. */
    private fun nextProcess(name: String): SharedPreferences {
        val copy = "next_${++copies}_$name"
        File(prefsDir, "$name.xml").copyTo(File(prefsDir, "$copy.xml"))
        return app.getSharedPreferences(copy, Context.MODE_PRIVATE)
    }

    /** Whether the next process launches by itself, and whether it takes the user to agree. */
    private fun nextLaunchesAndAgreed(): Pair<Boolean, Boolean> =
        AdbPairingRecord(nextProcess(RECORD)).launchesAllowed to
            nextProcess(SETUP).getBoolean("auto_setup_agreed", false)

    /** Whether this process launches by itself, and whether it takes the user to agree. */
    private fun nowLaunchesAndAgreed(): Pair<Boolean, Boolean> =
        pairingRecordOf(app).launchesAllowed to PrefsAgreementNote(app).read()

    @Test
    fun `that the launches stop is kept first, then the agreement, before the last launch has ended`() =
        runTest {
            lateinit var auto: AutoSetup
            auto = autoSetup(told { done += "$it, on: ${auto.state.value.agreed}" })
            auto.state.value
            auto.withdraw()
            runCurrent()
            assertEquals(
                listOf("launches stopped, on: false", "agreed false, on: false", "the last one ended, on: false"),
                done,
            )
        }

    @Test
    fun `either write that did not reach the disk is told, whichever it was, until the user agrees again`() =
        runTest {
            val rows =
                listOf(true to true, false to true, true to false, false to false).flatMap { (launches, agreement) ->
                    val auto = autoSetup(told(launches, agreement))
                    val before = auto.state.value
                    auto.withdraw()
                    runCurrent()
                    val after = auto.state.value
                    auto.agree()
                    runCurrent()
                    val label = "launches $launches, agreement $agreement"
                    val saved = launches && agreement
                    listOf(
                        Triple("$label: before", before, AutoSetupState(agreed = true)),
                        Triple("$label: after", after, AutoSetupState(agreed = false, stopUnsaved = !saved)),
                        Triple("$label: agreed again", auto.state.value, AutoSetupState(agreed = true)),
                    )
                }
            assertRows(rows)
        }

    @Test
    fun `each write says whether it reached the disk, holds in this process either way, and can be tried again`() {
        agreed()
        val record = pairingRecordOf(app)
        val note = PrefsAgreementNote(app)
        val stopped = withoutDisk { record.stopLaunches() }
        val takenBack = withoutDisk { note.write(false) }
        assertRows(
            listOf(
                Triple("launches stopped, saved", stopped, false),
                Triple("agreement taken back, saved", takenBack, false),
            ),
        )
        assertEquals("this process", false to false, nowLaunchesAndAgreed())
        assertEquals("the next", true to true, nextLaunchesAndAgreed())
        assertEquals("tried again", true to true, record.stopLaunches() to note.write(false))
        assertEquals("the next, after that", false to false, nextLaunchesAndAgreed())
    }

    @Test
    fun `a stop the disk did not take is said on the page, which offers it again, until it is saved`() =
        runTest {
            agreed()
            val auto = autoSetup(real())

            fun view() =
                STEPS.evaluate(
                    SET_UP.copy(autoSetupAgreed = auto.state.value.agreed, stopUnsaved = auto.state.value.stopUnsaved),
                )

            assertEquals("before", emptyList<SetupIssue>(), view().notices)
            withoutDisk {
                auto.withdraw()
                runCurrent()
            }
            assertEquals(AutoSetupState(agreed = false, stopUnsaved = true), auto.state.value)
            assertEquals(listOf(SetupIssue.STOP_NOT_SAVED), view().notices)
            assertEquals(true, SetupAction.STOP_AUTO_SETUP in view().pageActions)
            assertEquals("this process", false to false, nowLaunchesAndAgreed())
            assertEquals("the next", true to true, nextLaunchesAndAgreed())
            val logged = ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg to it.throwable }
            assertEquals(listOf("that the user stopped the automatic steps was not saved" to null), logged)

            auto.withdraw()
            runCurrent()
            assertEquals(AutoSetupState(agreed = false), auto.state.value)
            assertEquals(emptyList<SetupIssue>(), view().notices)
            assertEquals(false, SetupAction.STOP_AUTO_SETUP in view().pageActions)
            assertEquals("the next, after that", false to false, nextLaunchesAndAgreed())
        }

    private companion object {
        const val RECORD = "builtin_adb"
        const val SETUP = "setup"
    }
}
