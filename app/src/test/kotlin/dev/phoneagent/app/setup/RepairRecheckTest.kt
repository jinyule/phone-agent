package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [AutoSetup.repairStuck] reads the service again once it checked the permission and the unlock,
 * which are Binder calls and may take long: one the system bound meanwhile is not repaired, and
 * the budget is not spent on it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RepairRecheckTest {
    private val service = MutableStateFlow<Any?>(null)
    private val log = MemoryRepairLog()
    private var repairs = 0

    private fun TestScope.autoSetup(
        held: () -> Boolean,
        unlocked: () -> Boolean,
    ): AutoSetup =
        AutoSetup(
            note =
                object : AgreementNote {
                    override fun read(): Boolean = true

                    override fun write(agreed: Boolean): Boolean = true
                },
            helper = lazyOf(FakeHelperPort()),
            held = held,
            grantOf = { SelfGrant { GrantResult.GRANTED } },
            switch = { SwitchResult.ON },
            repair = {
                repairs++
                RepairResult.REPAIRED
            },
            unlocked = unlocked,
            budget = RepairBudget(log, { NOW }, limit = 1, windowMs = WINDOW_MS),
            probeScreens = {},
            launches = quietLaunches(),
            service = service,
            connectTimeoutMs = CONNECT_MS,
            scope = backgroundScope,
        )

    /** Repairs once on [auto]; what it came to: repairs, the budget kept, the repair's stage. */
    private fun TestScope.repairedBy(auto: AutoSetup): List<Any?> {
        auto.repairStuck()
        runCurrent()
        return listOf(repairs, log.times, auto.state.value.repair)
    }

    @Test
    fun `a service bound while the permission is checked is not repaired, and the budget is kept`() =
        runTest {
            val auto =
                autoSetup(
                    held = {
                        service.value = Any()
                        true
                    },
                    unlocked = { true },
                )

            assertRows(listOf(Triple("bound during held", repairedBy(auto), listOf(0, emptyList<Long>(), null))))
        }

    @Test
    fun `a service bound while the unlock is checked is not repaired, and the budget is kept`() =
        runTest {
            val auto =
                autoSetup(
                    held = { true },
                    unlocked = {
                        service.value = Any()
                        true
                    },
                )

            assertRows(listOf(Triple("bound during unlocked", repairedBy(auto), listOf(0, emptyList<Long>(), null))))
        }

    @Test
    fun `a service still not bound after both checks is repaired, and the budget spent`() =
        runTest {
            val auto = autoSetup(held = { true }, unlocked = { true })

            assertRows(
                listOf(Triple("not bound", repairedBy(auto), listOf(1, listOf(NOW), RepairStage.REPAIRED))),
            )
        }

    private companion object {
        const val NOW = 500L
        const val WINDOW_MS = 600_000L
        const val CONNECT_MS = 10_000L
    }
}
