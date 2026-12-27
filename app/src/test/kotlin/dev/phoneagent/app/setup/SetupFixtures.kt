package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.core.ports.SurfaceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A phone on Android 16 with everything set up, the helper running, in a build without a background
 * screen; the user agreed to the automatic steps.
 */
internal val SET_UP =
    SetupFacts(
        sdk = 36,
        wifi = true,
        wifiPending = false,
        developerOptions = DeveloperOptionsRead.ON,
        wirelessDebugging = true,
        notPaired = null,
        pairing = PairingState.IDLE,
        unpairing = null,
        keyLeft = false,
        notificationsOn = true,
        pairingChannelQuiet = false,
        pairingChannelOff = false,
        notificationsAsked = false,
        refusals = 0,
        helperConnected = true,
        launch = null,
        launchesStopped = false,
        permissionGranted = false,
        autoSetupAgreed = true,
        stopUnsaved = false,
        grant = null,
        accessibilityListed = true,
        accessibilityConnected = true,
        accessibilitySwitch = null,
        accessibilityRepair = null,
        capability = null,
        probeLate = false,
    )

/** A repair budget that never runs out: its log keeps nothing. */
internal fun noRepairLimit(): RepairBudget =
    RepairBudget(
        object : RepairLog {
            override fun read(): List<Long> = emptyList()

            override fun write(times: List<Long>) = Unit
        },
        clock = { 0L },
        limit = 1,
        windowMs = 1,
    )

/** Launches there are none of: stopping them is saved, letting them go on does nothing. */
internal fun quietLaunches(): AutoLaunches =
    object : AutoLaunches {
        override suspend fun stop(noted: (saved: Boolean) -> Unit) = noted(true)

        override fun resume() = Unit
    }

/** [RepairLog] in memory: what a process after this one would read. */
internal class MemoryRepairLog : RepairLog {
    var times: List<Long> = emptyList()

    override fun read(): List<Long> = times

    override fun write(times: List<Long>) {
        this.times = times
    }
}

/** Automatic steps the user has not agreed to, as the facts read them; a new one each time. */
internal fun noAutoSetup(): Lazy<StateFlow<AutoSetupState>> = lazyOf(MutableStateFlow(AutoSetupState(agreed = false)))

/** No background screens, as in a build where nothing provides them. */
internal fun noSurfaces(): Lazy<SurfaceManager?> = lazyOf(null)

/** A pairing the user never asked for, as the facts read it; a new one each time. */
internal fun idlePairing(): Lazy<StateFlow<PairingState>> = lazyOf(MutableStateFlow(PairingState.IDLE))

/** An unpairing the user never asked for, as the facts read it; a new one each time. */
internal fun notUnpairing(): Lazy<StateFlow<UnpairStage?>> = lazyOf(MutableStateFlow(null))

/** No key left of an unpairing, as the facts read it; a new one each time. */
internal fun noKeyLeft(): Lazy<StateFlow<Boolean>> = lazyOf(MutableStateFlow(false))

/** [SET_UP] with no helper connected, everything else in place. */
internal val NO_HELPER = SET_UP.copy(helperConnected = false)

internal val STEPS = SetupSteps(SetupConfig())

/** The view of [step] in [facts]. */
internal fun SetupFacts.step(step: SetupStep): StepView = STEPS.evaluate(this).steps.single { it.step == step }

internal fun report(
    kind: LaunchKind,
    repeats: Int = 1,
    atMs: Long = 0,
) = LaunchReport(kind, atMs, repeats, 0)

/**
 * Checks every row of [rows] (a label, what came out, what should have) before failing, so one
 * wrong row does not hide the others.
 */
internal fun <T> assertRows(rows: List<Triple<String, T, T>>) {
    val wrong =
        rows
            .filter { (_, actual, expected) ->
                actual != expected
            }.map { (label, actual, expected) ->
                "$label: $actual, want $expected"
            }
    org.junit.Assert.assertEquals(emptyList<String>(), wrong)
}
