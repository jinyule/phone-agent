package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [Pairing] when its client throws an [Error] rather than an exception: the error reaches the
 * setup's scope, and the stage is where the search stands, so the user can pair again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingErrorTest {
    private val config = SetupConfig(pairingSearchMs = WINDOW_MS, pairingPortWaitMs = WAIT_MS)
    private val code = checkNotNull(PairingInput.code("482913"))

    /** The notices in order, as `ask(problem, invalid)`, `pairing`, `paired`, `withdraw`, `replied`. */
    private val shown = mutableListOf<String>()

    /** What the setup's scope was handed. */
    private val failures = mutableListOf<Throwable>()

    /** The client's answers, one per try, in order. */
    private val answers = ArrayDeque<() -> PairingOutcome>()

    private val notices =
        object : PairingNotices {
            override fun ask(
                problem: PairingProblem?,
                invalid: Boolean,
            ) {
                shown += "ask($problem, $invalid)"
            }

            override fun pairing() {
                shown += "pairing"
            }

            override fun paired() {
                shown += "paired"
            }

            override fun withdraw() {
                shown += "withdraw"
            }

            override fun replied() {
                shown += "replied"
            }

            override fun available(): Boolean = true

            override fun askAgain(problem: PairingProblem?) {
                shown += "askAgain($problem)"
            }
        }

    private val note =
        object : PairingNote {
            var kept: PairingProblem? = null

            override fun read(): PairingProblem? = kept

            override fun write(problem: PairingProblem?) {
                kept = problem
            }
        }

    private lateinit var pairing: Pairing
    private lateinit var search: PairingSearch

    /** On a scope as the setup's: a failure goes to its handler, and the rest goes on. */
    private fun TestScope.flow(): PairingFlow {
        val scope =
            CoroutineScope(
                backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job) +
                    CoroutineExceptionHandler { _, failed -> failures += failed },
            )
        val ports = {
            flow {
                emit(PortChange.Announced(PORT))
                awaitCancellation()
            }
        }
        search =
            PairingSearch(ports, scope, config, { testScheduler.currentTime }) {
                pairing.searchEnded()
                notices.withdraw()
            }
        pairing = Pairing({ _, _ -> answers.removeFirst()() }, search, note, paired = { shown += "launches" })
        return PairingFlow(pairing, notices, scope, BUDGET_MS)
    }

    @Test(timeout = TIMEOUT_MS)
    fun `an error from the client goes on to the setup's scope, and the stage is the search's again`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            val failure = AssertionError("the client failed")
            answers += { throw failure }

            flow.submit(code, PORT)
            runCurrent()

            assertEquals(listOf<Throwable>(failure), failures)
            assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
            assertEquals(true, search.searching)
            assertEquals(null, note.kept)
            search.stop()
            runCurrent()
            assertEquals(PairingState.IDLE, pairing.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `an error once the search ended leaves the stage idle`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            val failure = AssertionError("the client failed")
            answers += {
                search.stop()
                throw failure
            }

            flow.submit(code, PORT)
            runCurrent()

            assertEquals(listOf<Throwable>(failure), failures)
            assertEquals(PairingState.IDLE, pairing.state.value)
            assertEquals(false, search.searching)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply the client answers with an error asks again, ends in time, and the next code pairs`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            shown.clear()
            answers += { throw NoClassDefFoundError("a class this ROM lacks") }
            var done = 0

            flow.reply("482913") { done++ }
            runCurrent()

            val afterError =
                listOf(
                    failures.map { it.javaClass.name },
                    shown.toList(),
                    done,
                    pairing.state.value.stage,
                )
            val facts = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED, pairing = pairing.state.value)
            val busy = STEPS.evaluate(facts).pairing?.busy
            shown.clear()
            answers += { PairingOutcome.PAIRED }
            flow.reply("482913") { done++ }
            runCurrent()
            assertRows(
                listOf(
                    Triple(
                        "after the error",
                        afterError,
                        listOf(
                            listOf(NoClassDefFoundError::class.java.name),
                            listOf("replied", "pairing", "ask(null, false)"),
                            1,
                            PairingStage.SEARCHING,
                        ),
                    ),
                    Triple("the page busy", busy, false),
                    Triple(
                        "the next code",
                        listOf(shown.toList(), done, pairing.state.value),
                        listOf(listOf("replied", "pairing", "withdraw", "paired", "launches"), 2, PairingState.IDLE),
                    ),
                ),
            )
        }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
        const val BUDGET_MS = 8_000L
        const val PORT = 40_001
    }
}
