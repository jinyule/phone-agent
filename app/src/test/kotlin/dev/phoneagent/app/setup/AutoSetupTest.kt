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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import java.util.concurrent.atomic.AtomicBoolean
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

    /** What turning accessibility on comes to; each time it is turned on counts in [switched]. */
    private var switching: () -> SwitchResult = { SwitchResult.ON }
    private var switched = 0

    /** How often the background screens were probed again. */
    private var screensProbed = 0

    /** The accessibility service as bound; [bindOnSwitch] binds it when turned on, as the system would. */
    private val service = MutableStateFlow<Any?>(null)
    private var bindOnSwitch = true

    private class Note(
        var agreed: Boolean,
    ) : AgreementNote {
        var reads = 0
        var writes = 0

        override fun read(): Boolean {
            reads++
            return agreed
        }

        override fun write(agreed: Boolean): Boolean {
            writes++
            this.agreed = agreed
            return true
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
            switch = {
                switched++
                // Turning on that does not stop fails here, not by running on.
                check(switched <= MAX_SWITCHES) { "turned on more than $MAX_SWITCHES times" }
                switching().also { if (it == SwitchResult.ON && bindOnSwitch) service.value = Any() }
            },
            repair = { RepairResult.REPAIRED },
            unlocked = { true },
            budget = noRepairLimit(),
            probeScreens = { screensProbed++ },
            launches = quietLaunches(),
            service = service,
            connectTimeoutMs = CONNECT_MS,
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
    fun `a grant just granted turns accessibility on, and the service bound makes it connected`() =
        runTest {
            answer = grants()
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.start()
            runCurrent()
            assertEquals(1, switched)
            assertEquals(SwitchStage.CONNECTED, auto.state.value.accessibility)
        }

    @Test
    fun `a service the system does not bind in time is not bound, and until then it is under way`() =
        runTest {
            answer = grants()
            bindOnSwitch = false
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.start()
            runCurrent()
            assertEquals(SwitchStage.SWITCHING, auto.state.value.accessibility)
            advanceTimeBy(CONNECT_MS - 1)
            runCurrent()
            assertEquals(SwitchStage.SWITCHING, auto.state.value.accessibility)
            advanceTimeBy(2)
            runCurrent()
            assertEquals(SwitchStage.NOT_BOUND, auto.state.value.accessibility)
        }

    @Test
    fun `with the permission held, only the user agreeing turns accessibility on`() =
        runTest {
            held = true
            val auto = autoSetup()
            auto.start()
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            helper.set(FakeHelperPort.connected(OTHER_PID))
            auto.reprobe()
            runCurrent()
            assertEquals(listOf(0, 0), listOf(switched, asked.size))
            auto.agree()
            runCurrent()
            assertEquals(1, switched)
            assertEquals(SwitchStage.CONNECTED, auto.state.value.accessibility)
        }

    @Test
    fun `before the user agreed accessibility is not turned on either`() =
        runTest {
            note.agreed = false
            held = true
            val auto = autoSetup()
            auto.start()
            helper.set(FakeHelperPort.connected(PID))
            auto.reprobe()
            runCurrent()
            assertEquals(0, switched)
            assertEquals(null, auto.state.value.accessibility)
        }

    @Test
    fun `agreeing without the permission asks the helper, and its grant turns accessibility on`() =
        runTest {
            note.agreed = false
            answer = grants()
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.start()
            runCurrent()
            auto.agree()
            runCurrent()
            assertEquals(listOf(1, 1), listOf(asked.size, switched))
        }

    @Test
    fun `a grant that is not granted turns nothing on`() =
        runTest {
            val rows =
                listOf(GrantResult.FAILED, GrantResult.NOT_ALLOWED).map { result ->
                    // Held all the same, as a grant that could not be confirmed may be: only a grant counts.
                    answer = {
                        held = true
                        result
                    }
                    val before = switched
                    held = false
                    autoSetup(FakeHelperPort(FakeHelperPort.connected(PID + result))).start()
                    runCurrent()
                    Triple("$result", switched - before, 0)
                }
            assertRows(rows)
        }

    @Test
    fun `each way turning on ends is where it stands, also one that throws`() =
        runTest {
            held = true
            val rows =
                listOf<Pair<SwitchResult, SwitchStage>>(
                    SwitchResult.NOT_KEPT to SwitchStage.NOT_KEPT,
                    SwitchResult.REFUSED to SwitchStage.REFUSED,
                ).map { (result, want) ->
                    switching = { result }
                    val auto = autoSetup()
                    auto.agree()
                    runCurrent()
                    Triple("$result", auto.state.value.accessibility, want)
                }
            assertRows(rows)
            switching = { throw IllegalStateException("the settings provider went away") }
            val failures = mutableListOf<Throwable>()
            val handler = CoroutineExceptionHandler { _, failed -> failures += failed }
            val auto =
                autoSetup(
                    scope =
                        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler),
                )
            auto.agree()
            runCurrent()
            assertEquals(SwitchStage.NOT_KEPT, auto.state.value.accessibility)
            assertEquals(listOf(IllegalStateException::class.java), failures.map { it.javaClass })
        }

    @Test
    fun `while it is under way, agreeing again does not turn it on twice`() =
        runTest {
            held = true
            bindOnSwitch = false
            val auto = autoSetup()
            auto.agree()
            runCurrent()
            auto.agree()
            runCurrent()
            assertEquals(1, switched)
            advanceTimeBy(CONNECT_MS + 1)
            runCurrent()
            assertEquals(SwitchStage.NOT_BOUND, auto.state.value.accessibility)
        }

    @Test
    fun `a refused write has the helper asked for the permission once more, and granted, it is turned on again`() =
        runTest {
            held = true
            val results = ArrayDeque(listOf(SwitchResult.REFUSED, SwitchResult.ON))
            switching = { results.removeFirst() }
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.agree()
            runCurrent()
            assertEquals(listOf("$PID $PERMISSION"), asked)
            assertEquals(2, switched)
            val connected = AutoSetupState(true, GrantMark(PID, GrantStage.GRANTED), SwitchStage.CONNECTED, PID)
            assertEquals(connected, auto.state.value)
        }

    @Test
    fun `refused again after that, it stays refused, and that helper is not asked a third time`() =
        runTest {
            held = true
            switching = { SwitchResult.REFUSED }
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.start()
            auto.agree()
            runCurrent()
            assertEquals(listOf(1, 2), listOf(asked.size, switched))
            assertEquals(SwitchStage.REFUSED, auto.state.value.accessibility)
            // Connecting again asks nothing; probing again writes once more, and asks nothing either.
            helper.set(FakeHelperPort.connected(PID))
            runCurrent()
            auto.reprobe()
            runCurrent()
            assertEquals(listOf(1, 3), listOf(asked.size, switched))
            assertEquals(AutoSetupState(true, null, SwitchStage.REFUSED, PID), auto.state.value)
        }

    @Test
    fun `another helper is asked once more too`() =
        runTest {
            held = true
            switching = { SwitchResult.REFUSED }
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.agree()
            runCurrent()
            helper.set(FakeHelperPort.connected(OTHER_PID))
            auto.reprobe()
            runCurrent()
            assertEquals(listOf("$PID $PERMISSION", "$OTHER_PID $PERMISSION"), asked)
            assertEquals(listOf(4, OTHER_PID), listOf(switched, auto.state.value.regranted))
        }

    @Test
    fun `while the helper is asked once more, the write is refused and the grant under way`() =
        runTest {
            held = true
            switching = { SwitchResult.REFUSED }
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            val seen = mutableListOf<AutoSetupState>()
            answer = {
                seen += auto.state.value
                GrantResult.FAILED
            }
            auto.agree()
            runCurrent()
            val asking = AutoSetupState(true, GrantMark(PID, GrantStage.GRANTING), SwitchStage.REFUSED, PID)
            assertEquals(listOf(asking), seen)
            assertEquals(
                AutoSetupState(true, GrantMark(PID, GrantStage.FAILED), SwitchStage.REFUSED, PID),
                auto.state.value,
            )
            assertEquals(1, switched)
        }

    @Test
    fun `turning it on again is the user's agreement too, and turns it on`() =
        runTest {
            note.agreed = false
            held = true
            val auto = autoSetup()
            auto.reopen()
            runCurrent()
            assertEquals(listOf(1, 1), listOf(note.writes, switched))
            assertEquals(AutoSetupState(true, accessibility = SwitchStage.CONNECTED), auto.state.value)
        }

    @Test
    fun `a reprobe turns accessibility on again only after a write of this process failed`() =
        runTest {
            held = true
            val rows =
                listOf(
                    Triple("never turned on", null, 0),
                    Triple("connected", SwitchResult.ON, 0),
                    Triple("not bound", SwitchResult.ON, 0),
                    Triple("not kept", SwitchResult.NOT_KEPT, 1),
                    Triple("refused", SwitchResult.REFUSED, 1),
                ).map { (label, first, want) ->
                    service.value = null
                    bindOnSwitch = label != "not bound"
                    val auto = autoSetup()
                    if (first != null) {
                        switching = { first }
                        auto.agree()
                        runCurrent()
                        advanceTimeBy(CONNECT_MS + 1)
                        runCurrent()
                    }
                    switching = { SwitchResult.ON }
                    val before = switched
                    auto.reprobe()
                    runCurrent()
                    Triple("$label, ${auto.state.value.accessibility}", switched - before, want)
                }
            assertRows(rows)
        }

    @Test
    fun `a reprobe has the background screens probed again, also before the user agreed, and nothing else does`() =
        runTest {
            held = true
            val rows =
                listOf<Triple<String, Boolean, (AutoSetup) -> Unit>>(
                    Triple("reprobe", true, { it.reprobe() }),
                    Triple("reprobe, not agreed", false, { it.reprobe() }),
                    Triple("start", true, { it.start() }),
                    Triple("agree", false, { it.agree() }),
                    Triple("reopen", true, { it.reopen() }),
                ).map { (label, agreed, act) ->
                    note.agreed = agreed
                    val auto = autoSetup()
                    val before = screensProbed
                    act(auto)
                    runCurrent()
                    Triple(label, screensProbed - before, if (label.startsWith("reprobe")) 1 else 0)
                }
            assertRows(rows)
        }

    /** The helper's answer once it granted: the app holds the permission from then on. */
    private fun grants(): () -> Int =
        {
            held = true
            GrantResult.GRANTED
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
                    switch = { SwitchResult.ON },
                    repair = { RepairResult.REPAIRED },
                    unlocked = { true },
                    budget = noRepairLimit(),
                    probeScreens = {},
                    launches = quietLaunches(),
                    service = MutableStateFlow(Any()),
                    connectTimeoutMs = CONNECT_MS,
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

    @Test
    fun `a write refused while the helper is still answering does not ask it again until it answered`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        val scope = CoroutineScope(SupervisorJob() + threads.asCoroutineDispatcher())
        try {
            val calls = AtomicInteger()
            val holds = AtomicBoolean()
            val switches = AtomicInteger()
            helper.set(FakeHelperPort.connected(PID))
            val auto =
                AutoSetup(
                    note = note,
                    helper = lazyOf(helper),
                    held = { holds.get() },
                    grantOf = {
                        SelfGrant {
                            // Only the first call is held; a later one answers at once, failed.
                            if (calls.incrementAndGet() > 1) return@SelfGrant GrantResult.FAILED
                            entered.countDown()
                            check(release.await(TIMEOUT_S, TimeUnit.SECONDS)) { "the grant was not released" }
                            GrantResult.GRANTED
                        }
                    },
                    switch = {
                        switches.incrementAndGet()
                        SwitchResult.REFUSED
                    },
                    repair = { RepairResult.REPAIRED },
                    unlocked = { true },
                    budget = noRepairLimit(),
                    probeScreens = {},
                    launches = quietLaunches(),
                    service = MutableStateFlow(null),
                    connectTimeoutMs = CONNECT_MS,
                    scope = scope,
                )
            auto.start()
            assertTrue("the helper is answering", entered.await(TIMEOUT_S, TimeUnit.SECONDS))
            // The permission is there before the answer; turned on again meanwhile, the write is refused.
            holds.set(true)
            runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_S)) { auto.reopen().join() } }
            val meanwhile = auto.state.value
            assertEquals(
                "asked once, not once more",
                listOf(1, 1, SwitchStage.REFUSED, null),
                listOf(calls.get(), switches.get(), meanwhile.accessibility, meanwhile.regranted),
            )
            release.countDown()
            // Granted: turned on again, refused again, and then that helper is asked once more.
            runBlocking {
                withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_S)) {
                    auto.state.first { it.grant?.stage == GrantStage.FAILED }
                }
            }
            assertEquals(listOf(2, 2, PID), listOf(calls.get(), switches.get(), auto.state.value.regranted))
        } finally {
            release.countDown()
            scope.cancel()
            threads.shutdown()
        }
    }

    private companion object {
        const val TIMEOUT_S = 20L
        const val MAX_SWITCHES = 6
        const val CONNECT_MS = 10_000L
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
