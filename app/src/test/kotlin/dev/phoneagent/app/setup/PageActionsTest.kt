package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.NotPairedReason
import org.junit.Assert.assertEquals
import org.junit.Test

/** The page's own actions at its foot, by Android version and pairing. */
class PageActionsTest {
    private val probe = listOf(SetupAction.REPROBE)
    private val paired = listOf(SetupAction.REPROBE, SetupAction.RE_PAIR, SetupAction.UNPAIR)

    /** [SET_UP], not agreed: what stops the automatic steps has its own cell. */
    private val setUp = SET_UP.copy(autoSetupAgreed = false)

    @Test
    fun `from Android 14 probe again always shows, pair again and unpair only while paired, below 14 none`() {
        val rows =
            listOf(
                Row(30, null, helper = true, emptyList()),
                Row(33, null, helper = true, emptyList()),
                Row(33, null, helper = false, emptyList()),
                Row(33, NotPairedReason.NEVER_PAIRED, helper = false, emptyList()),
                Row(34, null, helper = true, paired),
                Row(34, null, helper = false, paired),
                Row(34, NotPairedReason.NEVER_PAIRED, helper = false, probe),
                Row(34, NotPairedReason.IDENTITY_REPLACED, helper = false, probe),
                Row(34, NotPairedReason.USER_UNPAIRED, helper = false, probe),
                // A helper still runs on the pairing the record no longer holds: nothing to pair again.
                Row(34, NotPairedReason.IDENTITY_REPLACED, helper = true, probe),
                Row(36, null, helper = true, paired),
                Row(36, NotPairedReason.NEVER_PAIRED, helper = false, probe),
            ).map { row ->
                val facts = setUp.copy(sdk = row.sdk, notPaired = row.notPaired, helperConnected = row.helper)
                Triple("$row", STEPS.evaluate(facts).pageActions, row.expected)
            }
        assertRows(rows)
    }

    @Test
    fun `the page's own actions do not depend on where the setup stands`() {
        val scratch =
            NO_HELPER.copy(
                wifi = false,
                developerOptions = DeveloperOptionsRead.OFF,
                wirelessDebugging = false,
                autoSetupAgreed = false,
                accessibilityListed = false,
                accessibilityConnected = false,
            )
        assertEquals(paired, STEPS.evaluate(scratch).pageActions)
        assertEquals(paired, STEPS.evaluate(setUp.copy(permissionGranted = true)).pageActions)
    }

    @Test
    fun `while a code is paired with there is no unpairing, while it is searched for there is`() {
        val rows =
            listOf(
                PairingStage.IDLE to paired,
                PairingStage.SEARCHING to paired,
                PairingStage.PAIRING to paired - SetupAction.UNPAIR,
            ).map { (stage, want) ->
                val facts = setUp.copy(pairing = PairingState(stage, null))
                Triple("$stage", STEPS.evaluate(facts).pageActions, want)
            }
        assertRows(rows)
    }

    @Test
    fun `once unpaired, what that left can be unpaired again, but while a code is paired with`() {
        val unpaired = setUp.copy(notPaired = NotPairedReason.USER_UNPAIRED, helperConnected = false)
        val left = unpaired.copy(keyLeft = true)
        val rows =
            listOf(
                Triple("nothing left", unpaired, probe),
                Triple("key left", left, probe + SetupAction.UNPAIR),
                Triple("failed", unpaired.copy(unpairing = UnpairStage.FAILED), probe + SetupAction.UNPAIR),
                Triple("pairing", left.copy(pairing = PairingState(PairingStage.PAIRING, null)), probe),
                Triple("paired since", left.copy(notPaired = null), paired),
                Triple("paired since, replaced", left.copy(notPaired = NotPairedReason.IDENTITY_REPLACED), probe),
            ).map { (label, facts, want) -> Triple(label, STEPS.evaluate(facts).pageActions, want) }
        assertRows(rows)
    }

    @Test
    fun `while the app unpairs only that shows, under way, also once the record is cleared`() {
        val shown = listOf(SetupAction.REPROBE, SetupAction.UNPAIR)
        val unpairing = setUp.copy(unpairing = UnpairStage.UNPAIRING)
        val rows =
            listOf(
                Triple("recorded", unpairing, shown to true),
                Triple("record cleared", unpairing.copy(notPaired = NotPairedReason.USER_UNPAIRED), shown to true),
                Triple("failed, still paired", setUp.copy(unpairing = UnpairStage.FAILED), paired to false),
                Triple("none", setUp, paired to false),
            ).map { (label, facts, want) ->
                val view = STEPS.evaluate(facts)
                Triple(label, view.pageActions to view.unpairing, want)
            }
        assertRows(rows)
    }

    @Test
    fun `from Android 14 the automatic steps can be stopped while the user agrees, unless a code is paired with`() {
        val stop = SetupAction.STOP_AUTO_SETUP
        val never = SET_UP.copy(notPaired = NotPairedReason.NEVER_PAIRED)
        val unsaved = setUp.copy(launchesStopped = true, stopUnsaved = true)
        val pairing = PairingState(PairingStage.PAIRING, null)
        val searching = PairingState(PairingStage.SEARCHING, null)
        val rows =
            listOf(
                Triple("agreed", SET_UP, paired + stop),
                Triple("agreed, not paired", never, probe + stop),
                Triple("agreed on 14", SET_UP.copy(sdk = 34), paired + stop),
                Triple("agreed on 13", SET_UP.copy(sdk = 33), emptyList()),
                Triple("not agreed", setUp, paired),
                Triple("stopped", setUp.copy(launchesStopped = true), paired),
                Triple("stopped, not saved", unsaved, paired + stop),
                Triple("agreed, pairing", SET_UP.copy(pairing = pairing), paired - SetupAction.UNPAIR),
                Triple("not saved, pairing", unsaved.copy(pairing = pairing), paired - SetupAction.UNPAIR),
                Triple("agreed, searching", SET_UP.copy(pairing = searching), paired + stop),
            ).map { (label, facts, want) -> Triple(label, STEPS.evaluate(facts).pageActions, want) }
        assertRows(rows)
    }

    private data class Row(
        val sdk: Int,
        val notPaired: NotPairedReason?,
        val helper: Boolean,
        val expected: List<SetupAction>,
    )
}
