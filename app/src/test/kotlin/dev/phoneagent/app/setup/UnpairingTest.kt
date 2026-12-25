package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.NotPairedReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [Unpairing] over a fake pairing and app, and what the pairing step says of it. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnpairingTest {
    /** What it asked for, in order. */
    private val asked = mutableListOf<String>()

    /** What its scope was left to handle. */
    private val failures = mutableListOf<Throwable>()

    private fun TestScope.unpairing(unpair: suspend () -> Boolean): Unpairing {
        val handler = CoroutineExceptionHandler { _, failure -> failures += failure }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)
        return Unpairing(scope, { asked += "pairing" }) {
            asked += "app"
            unpair()
        }
    }

    @Test
    fun `it forgets the pairing asked for, then unpairs, and is under way at once until that is over`() =
        runTest {
            val over = CompletableDeferred<Boolean>()
            val unpairing = unpairing { over.await() }
            assertNull("before any", unpairing.state.value)
            unpairing.start()
            assertEquals("before anything ran", UnpairStage.UNPAIRING, unpairing.state.value)
            runCurrent()
            assertEquals(listOf("pairing", "app"), asked)
            assertEquals(UnpairStage.UNPAIRING, unpairing.state.value)
            over.complete(true)
            runCurrent()
            assertNull("the key is gone", unpairing.state.value)
        }

    @Test
    fun `asked again while one is under way it does nothing more, and after it unpairs again`() =
        runTest {
            val over = CompletableDeferred<Boolean>()
            val unpairing = unpairing { over.await() }
            unpairing.start()
            unpairing.start()
            runCurrent()
            unpairing.start()
            runCurrent()
            assertEquals(listOf("pairing", "app"), asked)
            over.complete(true)
            runCurrent()
            unpairing.start()
            runCurrent()
            assertEquals(listOf("pairing", "app", "pairing", "app"), asked)
        }

    @Test
    fun `a key not deleted is kept as such until the next one`() =
        runTest {
            var deleted = false
            val unpairing = unpairing { deleted }
            unpairing.start()
            runCurrent()
            assertEquals(UnpairStage.KEY_LEFT, unpairing.state.value)
            deleted = true
            unpairing.start()
            assertEquals(UnpairStage.UNPAIRING, unpairing.state.value)
            runCurrent()
            assertNull(unpairing.state.value)
        }

    @Test
    fun `one that fails otherwise is over, and can be asked for again`() =
        runTest {
            val failure = IllegalStateException("not foreseen")
            val unpairing = unpairing { throw failure }
            unpairing.start()
            runCurrent()
            assertEquals(listOf<Throwable>(failure), failures)
            assertNull(unpairing.state.value)
            unpairing.start()
            runCurrent()
            assertEquals(listOf("pairing", "app", "pairing", "app"), asked)
        }

    @Test
    fun `the pairing step says the user unpaired, and when some of the key is left, each with its ways on`() {
        val unpaired = NO_HELPER.copy(notPaired = NotPairedReason.USER_UNPAIRED)
        val ways = listOf(SetupAction.START_PAIRING, SetupAction.OPEN_DEVELOPER_OPTIONS)
        val keyLeft = unpaired.copy(unpairing = UnpairStage.KEY_LEFT)
        val failed = PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE)
        val rows =
            listOf(
                Triple("unpaired", unpaired, SetupIssue.USER_UNPAIRED to ways),
                Triple("some key left", keyLeft, SetupIssue.USER_UNPAIRED_KEY_LEFT to ways),
                Triple(
                    "never paired, a key left before",
                    keyLeft.copy(notPaired = NotPairedReason.NEVER_PAIRED),
                    SetupIssue.NOT_PAIRED to listOf(SetupAction.START_PAIRING),
                ),
                Triple(
                    "a try since that failed",
                    unpaired.copy(pairing = failed),
                    SetupIssue.PAIRING_WRONG_CODE to listOf(SetupAction.START_PAIRING),
                ),
            ).map { (label, facts, want) ->
                val (issue, actions) = want
                Triple(
                    label,
                    facts.step(SetupStep.PAIRING),
                    StepView(SetupStep.PAIRING, StepStatus.TODO, issue, actions),
                )
            }
        assertRows(rows)
        assertEquals("nothing to retry", StepView(SetupStep.HELPER, StepStatus.TODO), unpaired.step(SetupStep.HELPER))
    }
}
