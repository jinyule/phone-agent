package dev.phoneagent.app.setup

import android.Manifest
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [AutoSetup]: the grant is asked of each helper once, only once the user agreed (design §2.3 step
 * 5, §2.5), over a fake helper and grant, in virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AutoSetupTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val helper = FakeHelperPort()
    private val note = Note(agreed = true)
    private var held = false

    /** What the helper answers, or throws. */
    private var answer: () -> Int = { GrantResult.GRANTED }

    /** Each grant asked, as `pid permission`, in order. */
    private val asked = mutableListOf<String>()

    private class Note(
        var agreed: Boolean,
    ) : AgreementNote {
        var reads = 0
        var writes = 0

        override fun read(): Boolean {
            reads++
            return agreed
        }

        override fun write() {
            writes++
            agreed = true
        }
    }

    private fun TestScope.autoSetup(
        port: FakeHelperPort = helper,
        scope: CoroutineScope = backgroundScope,
    ): AutoSetup =
        AutoSetup(
            note = note,
            helper = lazyOf(port),
            held = { held },
            grantOf = { connected ->
                SelfGrant { permission ->
                    asked += "${connected.pid} $permission"
                    answer()
                }
            },
            scope = scope,
        )

    @Test
    fun `a helper that connects again with the same pid is asked once`() =
        runTest {
            val auto = autoSetup()
            auto.start()
            runCurrent()
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            assertEquals(listOf("$PID $PERMISSION"), asked)
            assertEquals(GrantMark(PID, GrantStage.GRANTED), auto.state.value.grant)
        }

    @Test
    fun `a helper with another pid is asked again`() =
        runTest {
            val auto = autoSetup()
            auto.start()
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            helper.set(FakeHelperPort.died(PID))
            runCurrent()
            helper.set(FakeHelperPort.connected(OTHER_PID))
            runCurrent()
            assertEquals(listOf("$PID $PERMISSION", "$OTHER_PID $PERMISSION"), asked)
            assertEquals(GrantMark(OTHER_PID, GrantStage.GRANTED), auto.state.value.grant)
        }

    @Test
    fun `the helper connected when it starts is asked then`() =
        runTest {
            helper.set(FakeHelperPort.connected(PID))
            autoSetup().start()
            runCurrent()
            assertEquals(listOf("$PID $PERMISSION"), asked)
        }

    @Test
    fun `before the user agreed no helper is asked, also on a reprobe, and agreeing asks the one connected`() =
        runTest {
            note.agreed = false
            val auto = autoSetup()
            auto.start()
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            helper.set(FakeHelperPort.connected(OTHER_PID))
            auto.reprobe()
            runCurrent()
            assertEquals(emptyList<String>(), asked)
            assertEquals(AutoSetupState(agreed = false), auto.state.value)
            auto.agree()
            runCurrent()
            assertEquals(listOf("$OTHER_PID $PERMISSION"), asked)
            assertEquals(listOf(1, 1), listOf(note.reads, note.writes))
            assertEquals(AutoSetupState(agreed = true, GrantMark(OTHER_PID, GrantStage.GRANTED)), auto.state.value)
        }

    @Test
    fun `an app that holds the permission already asks no helper`() =
        runTest {
            held = true
            val auto = autoSetup()
            auto.start()
            helper.set(FakeHelperPort.connected(PID))
            auto.agree()
            auto.reprobe()
            runCurrent()
            assertEquals(emptyList<String>(), asked)
            assertEquals(null, auto.state.value.grant)
        }

    @Test
    fun `a change that comes late asks no helper that went away meanwhile`() =
        runTest {
            autoSetup().start()
            runCurrent()
            helper.set(FakeHelperPort.connected(PID))
            helper.set(FakeHelperPort.died(PID))
            runCurrent()
            assertEquals(emptyList<String>(), asked)
        }

    @Test
    fun `each answer is where the grant stands, and a call that throws is one not answered`() =
        runTest {
            val rows =
                listOf(
                    "granted" to { GrantResult.GRANTED },
                    "not allowed" to { GrantResult.NOT_ALLOWED },
                    "failed" to { GrantResult.FAILED },
                    "unknown" to { UNKNOWN_RESULT },
                    "gone" to { throw HelperCallException("grantSelf: the helper is gone", IOException("closed")) },
                ).mapIndexed { at, (label, answering) ->
                    answer = answering
                    val auto = autoSetup(FakeHelperPort(FakeHelperPort.connected(PID + at)))
                    auto.start()
                    runCurrent()
                    Triple(label, auto.state.value.grant, GrantMark(PID + at, STAGES.getValue(label)))
                }
            assertRows(rows)
            assertEquals(
                listOf(
                    "the helper answered the grant with $UNKNOWN_RESULT, which this release does not know",
                    "helper ${PID + 4} did not answer the grant: java.io.IOException",
                ),
                ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg },
            )
        }

    @Test
    fun `while the helper answers, the grant is under way`() =
        runTest {
            lateinit var auto: AutoSetup
            var during: GrantMark? = null
            answer = {
                during = auto.state.value.grant
                GrantResult.FAILED
            }
            auto = autoSetup()
            helper.set(FakeHelperPort.connected(PID))
            auto.start()
            runCurrent()
            assertEquals(GrantMark(PID, GrantStage.GRANTING), during)
            assertEquals(GrantMark(PID, GrantStage.FAILED), auto.state.value.grant)
        }

    @Test
    fun `a call that fails otherwise leaves the grant not answered, not under way`() =
        runTest {
            answer = { throw AssertionError("not a helper failure") }
            val failures = mutableListOf<Throwable>()
            val handler = CoroutineExceptionHandler { _, failed -> failures += failed }
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)
            val auto = autoSetup(scope = scope)
            helper.set(FakeHelperPort.connected(PID))
            auto.start()
            runCurrent()
            assertEquals(GrantMark(PID, GrantStage.NO_ANSWER), auto.state.value.grant)
            assertEquals(listOf(AssertionError::class.java), failures.map { it.javaClass })
            scope.cancel()
        }

    @Test
    fun `a reprobe asks the same helper again, after a grant that failed`() =
        runTest {
            answer = { GrantResult.FAILED }
            val auto = autoSetup()
            helper.set(FakeHelperPort.connected(PID))
            auto.start()
            runCurrent()
            answer = { GrantResult.GRANTED }
            auto.reprobe()
            runCurrent()
            assertEquals(listOf("$PID $PERMISSION", "$PID $PERMISSION"), asked)
            assertEquals(GrantMark(PID, GrantStage.GRANTED), auto.state.value.grant)
        }

    @Test
    fun `a reprobe while the helper is still answering does not ask it twice`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        val scope = CoroutineScope(SupervisorJob() + threads.asCoroutineDispatcher())
        try {
            val calls = AtomicInteger()
            helper.set(FakeHelperPort.connected(PID))
            val auto =
                AutoSetup(
                    note = note,
                    helper = lazyOf(helper),
                    held = { false },
                    grantOf = {
                        SelfGrant {
                            // Only the first call is held: a second one answers at once, failed, so
                            // asking twice shows in the state and the count, not as a wait running out.
                            if (calls.incrementAndGet() > 1) return@SelfGrant GrantResult.FAILED
                            entered.countDown()
                            check(release.await(TIMEOUT_S, TimeUnit.SECONDS)) { "the grant was not released" }
                            GrantResult.GRANTED
                        }
                    },
                    scope = scope,
                )
            auto.start()
            assertTrue("the helper is answering", entered.await(TIMEOUT_S, TimeUnit.SECONDS))
            runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_S)) { auto.reprobe().join() } }
            assertEquals(1, calls.get())
            assertEquals(GrantMark(PID, GrantStage.GRANTING), auto.state.value.grant)
            release.countDown()
            runBlocking {
                withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_S)) {
                    auto.state.first { it.grant?.stage == GrantStage.GRANTED }
                }
            }
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            scope.cancel()
            threads.shutdown()
        }
    }

    private companion object {
        const val TIMEOUT_S = 20L
        const val PID = 4_321
        const val OTHER_PID = 4_400
        const val UNKNOWN_RESULT = 9
        const val PERMISSION = Manifest.permission.WRITE_SECURE_SETTINGS

        val STAGES =
            mapOf(
                "granted" to GrantStage.GRANTED,
                "not allowed" to GrantStage.NOT_ALLOWED,
                "failed" to GrantStage.FAILED,
                "unknown" to GrantStage.FAILED,
                "gone" to GrantStage.NO_ANSWER,
            )
    }
}
