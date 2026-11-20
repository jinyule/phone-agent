package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.NotPairedReason
import org.junit.Assert.assertEquals
import org.junit.Test

/** The page's own actions at its foot (decisions 11-20 08:4x), by Android version and pairing. */
class PageActionsTest {
    private val probe = listOf(SetupAction.REPROBE)
    private val both = listOf(SetupAction.REPROBE, SetupAction.RE_PAIR)

    @Test
    fun `from Android 14 probe again always shows and pair again only while paired, below 14 neither`() {
        val rows =
            listOf(
                Row(30, null, helper = true, emptyList()),
                Row(33, null, helper = true, emptyList()),
                Row(33, null, helper = false, emptyList()),
                Row(33, NotPairedReason.NEVER_PAIRED, helper = false, emptyList()),
                Row(34, null, helper = true, both),
                Row(34, null, helper = false, both),
                Row(34, NotPairedReason.NEVER_PAIRED, helper = false, probe),
                Row(34, NotPairedReason.IDENTITY_REPLACED, helper = false, probe),
                // A helper still runs on the pairing the record no longer holds: nothing to pair again.
                Row(34, NotPairedReason.IDENTITY_REPLACED, helper = true, probe),
                Row(36, null, helper = true, both),
                Row(36, NotPairedReason.NEVER_PAIRED, helper = false, probe),
            ).map { row ->
                val facts = SET_UP.copy(sdk = row.sdk, notPaired = row.notPaired, helperConnected = row.helper)
                Triple("$row", STEPS.evaluate(facts).pageActions, row.expected)
            }
        assertRows(rows)
    }

    @Test
    fun `the page's own actions do not depend on where the setup stands`() {
        val scratch =
            NO_HELPER.copy(
                wifi = false,
                developerOptions = false,
                wirelessDebugging = false,
                autoSetupAgreed = false,
                accessibilityListed = false,
                accessibilityConnected = false,
            )
        assertEquals(both, STEPS.evaluate(scratch).pageActions)
        assertEquals(both, STEPS.evaluate(SET_UP.copy(permissionGranted = true)).pageActions)
    }

    private data class Row(
        val sdk: Int,
        val notPaired: NotPairedReason?,
        val helper: Boolean,
        val expected: List<SetupAction>,
    )
}
