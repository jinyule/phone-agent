package dev.phoneagent.app.adb

import dev.phoneagent.core.adb.CommandFailure
import dev.phoneagent.core.adb.ConnectFailure
import dev.phoneagent.core.adb.ConnectResult
import dev.phoneagent.core.adb.PortSearchResult
import dev.phoneagent.core.adb.PortSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.security.UnrecoverableKeyException
import kotlin.coroutines.EmptyCoroutineContext

/** What the setup screens learn of automatic launches; HelperState.Connected holds a Binder: Robolectric. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LaunchReportTest {
    private val config =
        LaunchConfig(
            orphanResumeMs = LaunchConfig.MAX_WAIT_MS,
            handoffTimeoutMs = 1_000,
            minLaunchIntervalMs = INTERVAL_MS,
            earlyExitWindowMs = 30_000,
            earlyExitBackoffMs = listOf(INTERVAL_MS),
            maxEarlyExits = 2,
        )

    private val reports = MutableStateFlow<LaunchReport?>(null)
    private val rounds = MutableStateFlow(0L)

    /** What the next launches do, in order: return an outcome or throw; then NoHandoff. */
    private val next = ArrayDeque<() -> LaunchOutcome>()
    private var launches = 0

    /** How long each launch takes, in virtual ms, before it ends as [next] says. */
    private var launchMs = 0L

    /** What reached the scope's handler: failures no report says anything about. */
    private val crashes = mutableListOf<Throwable>()

    private fun TestScope.autoLaunch(helper: FakeHelperPort): HelperAutoLaunch {
        val crashed = CoroutineExceptionHandler { _, failure -> crashes += failure }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + crashed)
        val launch: suspend () -> LaunchOutcome = {
            launches++
            delay(launchMs)
            (next.removeFirstOrNull() ?: { LaunchOutcome.NoHandoff(0) })()
        }
        return HelperAutoLaunch(helper, launch, scope, config, reports, rounds) { testScheduler.currentTime }
    }

    private fun failed(reason: ConnectFailure?) =
        LaunchOutcome.NoConnection(
            PortSearchResult.Failed(reason?.let { ConnectResult.Failed(it, "detail") }, emptyList(), null),
        )

    @Test
    fun `every outcome has its kind`() {
        val expected =
            listOf(
                LaunchOutcome.Launched(1, PortSource.MDNS) to LaunchKind.LAUNCHED,
                LaunchOutcome.AlreadyConnected to LaunchKind.ALREADY_CONNECTED,
                LaunchOutcome.NotPaired(NotPairedReason.NEVER_PAIRED) to LaunchKind.NEVER_PAIRED,
                LaunchOutcome.NotPaired(NotPairedReason.IDENTITY_REPLACED) to LaunchKind.IDENTITY_REPLACED,
                LaunchOutcome.NotPaired(NotPairedReason.USER_UNPAIRED) to LaunchKind.USER_UNPAIRED,
                LaunchOutcome.WirelessDebuggingOff to LaunchKind.WIRELESS_DEBUGGING_OFF,
                LaunchOutcome.IdentityUnusable to LaunchKind.IDENTITY_UNUSABLE,
                LaunchOutcome.Unauthorized to LaunchKind.UNAUTHORIZED,
                failed(null) to LaunchKind.NO_CONNECTION,
                failed(ConnectFailure.UNREACHABLE) to LaunchKind.NO_CONNECTION,
                failed(ConnectFailure.TIMEOUT) to LaunchKind.NO_CONNECTION,
                failed(ConnectFailure.TLS) to LaunchKind.CONNECTION_ERROR,
                failed(ConnectFailure.PROTOCOL) to LaunchKind.CONNECTION_ERROR,
                failed(ConnectFailure.UNAUTHORIZED) to LaunchKind.UNAUTHORIZED,
                LaunchOutcome.NoNonce("no boot count") to LaunchKind.NO_NONCE,
                LaunchOutcome.CommandFailed(null, CommandFailure.TOO_LONG, 0) to LaunchKind.COMMAND_TOO_LONG,
                LaunchOutcome.CommandFailed(null, CommandFailure.REFUSED, 0) to LaunchKind.COMMAND_REFUSED,
                LaunchOutcome.CommandFailed(null, CommandFailure.CLOSED, 0) to LaunchKind.COMMAND_UNFINISHED,
                LaunchOutcome.CommandFailed(null, CommandFailure.PROTOCOL, 0) to LaunchKind.COMMAND_UNFINISHED,
                LaunchOutcome.CommandFailed(null, CommandFailure.OUTPUT_TOO_LARGE, 0) to LaunchKind.COMMAND_UNFINISHED,
                LaunchOutcome.CommandFailed(null, CommandFailure.TIMEOUT, 0) to LaunchKind.COMMAND_UNFINISHED,
                LaunchOutcome.CommandFailed(1, null, 3) to LaunchKind.COMMAND_EXIT_STATUS,
                LaunchOutcome.NoHandoff(15_000) to LaunchKind.NO_HANDOFF,
                LaunchOutcome.TooManyEarlyExits(5) to LaunchKind.TOO_MANY_EARLY_EXITS,
            )
        // Every row is checked before failing, so one wrong row does not hide the others.
        val wrong =
            expected
                .filter { (outcome, kind) -> outcome.kind() != kind }
                .map { (outcome, _) -> "$outcome -> ${outcome.kind()}" }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `every outcome is logged as its kind and its numbers, nothing more`() {
        val noConnection =
            LaunchOutcome.NoConnection(
                PortSearchResult.Failed(
                    ConnectResult.Failed(ConnectFailure.TLS, "TLS alert from $ADDRESS (peer adb-R5CT1234)"),
                    emptyList(),
                    null,
                ),
            )
        val expected =
            listOf(
                LaunchOutcome.Launched(1234, PortSource.MDNS) to "LAUNCHED pid=1234",
                LaunchOutcome.AlreadyConnected to "ALREADY_CONNECTED",
                LaunchOutcome.NotPaired(NotPairedReason.NEVER_PAIRED) to "NEVER_PAIRED",
                LaunchOutcome.WirelessDebuggingOff to "WIRELESS_DEBUGGING_OFF",
                LaunchOutcome.IdentityUnusable to "IDENTITY_UNUSABLE",
                LaunchOutcome.Unauthorized to "UNAUTHORIZED",
                noConnection to "CONNECTION_ERROR",
                LaunchOutcome.NoNonce("boot count unknown at $ADDRESS") to "NO_NONCE",
                LaunchOutcome.CommandFailed(1, null, 3) to "COMMAND_EXIT_STATUS exit=1 output_chars=3",
                LaunchOutcome.CommandFailed(null, CommandFailure.TOO_LONG, 0) to
                    "COMMAND_TOO_LONG exit=null output_chars=0",
                LaunchOutcome.NoHandoff(15_000) to "NO_HANDOFF waited_ms=15000",
                LaunchOutcome.TooManyEarlyExits(5) to "TOO_MANY_EARLY_EXITS exits=5",
            )
        assertEquals(expected.map { it.second }, expected.map { it.first.logged() })
    }

    @Test
    fun `a launch's log line holds no text of the outcome`() =
        runTest {
            ShadowLog.clear()
            next += {
                LaunchOutcome.NoConnection(
                    PortSearchResult.Failed(ConnectResult.Failed(ConnectFailure.TLS, ADDRESS), emptyList(), null),
                )
            }
            next += { LaunchOutcome.NoNonce("boot count unknown at $ADDRESS") }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            repeat(2) {
                auto.requestLaunch()
                runCurrent()
                advanceTimeBy(INTERVAL_MS)
            }
            assertEquals(2, launches)
            val logged = ShadowLog.getLogsForTag("PhoneAgentHelperLaunch").map { it.msg }
            assertEquals(emptyList<String>(), logged.filter { ADDRESS in it })
            assertEquals(
                listOf("helper launch: CONNECTION_ERROR", "helper launch: NO_NONCE"),
                logged.filter { it.startsWith("helper launch: ") },
            )
        }

    @Test
    fun `each launch is reported with its time, and runs of the same kind are counted`() =
        runTest {
            next += { LaunchOutcome.Unauthorized }
            next += { LaunchOutcome.Unauthorized }
            next += { LaunchOutcome.WirelessDebuggingOff }
            val helper = FakeHelperPort()
            val auto = autoLaunch(helper)
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.UNAUTHORIZED, 0, 1, 0), reports.value)
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.UNAUTHORIZED, INTERVAL_MS, 2, 0), reports.value)
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.WIRELESS_DEBUGGING_OFF, 2 * INTERVAL_MS, 1, 0), reports.value)
        }

    @Test
    fun `a key store that cannot be read is reported, not only logged`() =
        runTest {
            next += { throw IOException("key store") }
            next += { throw IOException("key store") }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.IDENTITY_UNREADABLE, 0, 1, 0), reports.value)
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.IDENTITY_UNREADABLE, INTERVAL_MS, 2, 0), reports.value)
        }

    @Test
    fun `a key store that cannot be read is logged by the classes along its causes, without their messages`() =
        runTest {
            ShadowLog.clear()
            next += { throw IOException("cannot open $KEYSTORE_TEXT", UnrecoverableKeyException(KEYSTORE_TEXT)) }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.IDENTITY_UNREADABLE, 0, 1, 0), reports.value)
            val failed =
                ShadowLog.getLogsForTag("PhoneAgentHelperLaunch").filter { it.msg.startsWith("helper launch failed") }
            assertEquals(
                listOf("helper launch failed: java.io.IOException < java.security.UnrecoverableKeyException"),
                failed.map { it.msg },
            )
            assertNull(failed.single().throwable)
            val logged =
                ShadowLog.getLogs().flatMap { item ->
                    listOf(item.msg.orEmpty()) + generateSequence(item.throwable) { it.cause }.map { "$it" }
                }
            assertEquals(emptyList<String>(), logged.filter { KEYSTORE_TEXT in it })
        }

    @Test
    fun `a launch whose class failed to initialize is logged by its causes' classes only`() =
        runTest {
            ShadowLog.clear()
            next += { throw ExceptionInInitializerError(IllegalStateException("adbd at $ADDRESS")) }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(emptyList<Throwable>(), crashes)
            assertEquals(LaunchReport(LaunchKind.UNEXPECTED_FAILURE, 0, 1, 0), reports.value)
            val failed =
                ShadowLog.getLogsForTag("PhoneAgentHelperLaunch").filter { it.msg.startsWith("helper launch failed") }
            assertEquals(
                listOf("helper launch failed: java.lang.ExceptionInInitializerError < java.lang.IllegalStateException"),
                failed.map { it.msg },
            )
            assertNull(failed.single().throwable)
        }

    @Test
    fun `any other failure but cancellation is reported as unexpected, and only its class is logged`() =
        runTest {
            ShadowLog.clear()
            next += { throw IllegalArgumentException("listener already in use for $ADDRESS") }
            next += { error("launcher bug at $ADDRESS") }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(emptyList<Throwable>(), crashes)
            assertEquals(LaunchReport(LaunchKind.UNEXPECTED_FAILURE, 0, 1, 0), reports.value)
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            runCurrent()
            assertEquals(LaunchReport(LaunchKind.UNEXPECTED_FAILURE, INTERVAL_MS, 2, 0), reports.value)
            val logged = ShadowLog.getLogsForTag("PhoneAgentHelperLaunch").map { "${it.msg} ${it.throwable}" }
            assertEquals(emptyList<String>(), logged.filter { ADDRESS in it })
            assertTrue(logged.toString(), logged.any { IllegalArgumentException::class.java.name in it })
            assertTrue(logged.toString(), logged.any { IllegalStateException::class.java.name in it })
        }

    @Test
    fun `a failure that reaches the launches' scope is logged by its causes' classes only`() {
        ShadowLog.clear()
        val failure = StackOverflowError("at $ADDRESS").initCause(IOException(KEYSTORE_TEXT))
        HelperAutoLaunch.logCrashes.handleException(EmptyCoroutineContext, failure)
        val crashed = ShadowLog.getLogsForTag("PhoneAgentHelperLaunch")
        assertEquals(
            listOf("helper launch crashed: java.lang.StackOverflowError < java.io.IOException"),
            crashed.map { it.msg },
        )
        assertNull(crashed.single().throwable)
    }

    @Test
    fun `every round of launches that ends counts, however it ended, and a request during one joins it`() =
        runTest {
            val helper = FakeHelperPort()
            next += { LaunchOutcome.NoHandoff(0) }
            // An error of the VM itself: launchLogged does not catch it, so the round reports nothing.
            next += { throw StackOverflowError("deep") }
            next += { LaunchOutcome.WirelessDebuggingOff }
            next += { LaunchOutcome.NoHandoff(0) }
            val auto = autoLaunch(helper)
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(1L, rounds.value)
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            runCurrent()
            assertEquals(1, crashes.size)
            assertEquals(2L, rounds.value)
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            auto.requestLaunch()
            advanceTimeBy(2 * INTERVAL_MS)
            assertEquals(4, launches)
            assertEquals(3L, rounds.value)
            helper.set(FakeHelperPort.connected())
            auto.requestLaunch()
            runCurrent()
            assertEquals(4, launches)
            assertEquals(4L, rounds.value)
        }

    @Test
    fun `a launch cancelled with its scope reports nothing`() =
        runTest {
            val crashed = CoroutineExceptionHandler { _, failure -> crashes += failure }
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + crashed)
            val launch: suspend () -> LaunchOutcome = {
                launches++
                awaitCancellation()
            }
            val auto = HelperAutoLaunch(FakeHelperPort(), launch, scope, config, reports) { testScheduler.currentTime }
            auto.start()
            auto.requestLaunch()
            runCurrent()
            assertEquals(1, launches)
            scope.cancel()
            runCurrent()
            assertNull(reports.value)
            assertEquals(emptyList<Throwable>(), crashes)
        }

    @Test
    fun `the early-exit limit is reported with the count, and trying again launches and starts the count over`() =
        runTest {
            val helper = FakeHelperPort()
            next += { diesSoon(helper) }
            next += { diesSoon(helper) }
            val auto = autoLaunch(helper)
            auto.start()
            auto.requestLaunch()
            advanceTimeBy(5 * INTERVAL_MS)
            runCurrent()
            assertEquals(2, launches)
            val limit = LaunchReport(LaunchKind.TOO_MANY_EARLY_EXITS, INTERVAL_MS + DIES_AFTER_MS, 1, 2)
            assertEquals(limit, reports.value)
            auto.retryNow()
            runCurrent()
            assertEquals(3, launches)
            assertEquals(LaunchKind.NO_HANDOFF, reports.value?.kind)
            assertEquals(0, reports.value?.earlyExits)
        }

    @Test
    fun `a run that finds a helper connected reports nothing`() =
        runTest {
            next += { LaunchOutcome.WirelessDebuggingOff }
            val helper = FakeHelperPort()
            val auto = autoLaunch(helper)
            auto.start()
            auto.requestLaunch()
            runCurrent()
            val first = reports.value
            helper.set(FakeHelperPort.connected())
            advanceTimeBy(INTERVAL_MS)
            auto.requestLaunch()
            runCurrent()
            assertEquals(1, launches)
            assertEquals(first, reports.value)
        }

    @Test
    fun `the slot tries again only once started`() =
        runTest {
            val slot = AutoLaunchSlot()
            assertFalse(slot.retry())
            slot.startOrRequest { autoLaunch(FakeHelperPort()) }
            assertTrue(slot.retry())
            runCurrent()
            assertEquals(1, launches)
        }

    @Test
    fun `pairing again clears a report of an identity a launch cannot use, and no other kind`() =
        runTest {
            next += { LaunchOutcome.IdentityUnusable }
            next += { LaunchOutcome.Unauthorized }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            auto.requestLaunch()
            runCurrent()
            val unusable = reports.value
            // The pairing replaced the identity: until the launch it requests ends, nothing is said.
            auto.paired()
            val cleared = reports.value
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            val refused = reports.value
            auto.paired()
            assertEquals(
                listOf(
                    LaunchReport(LaunchKind.IDENTITY_UNUSABLE, 0, 1, 0),
                    null,
                    LaunchReport(LaunchKind.UNAUTHORIZED, INTERVAL_MS, 1, 0),
                    LaunchReport(LaunchKind.UNAUTHORIZED, INTERVAL_MS, 1, 0),
                ),
                listOf(unusable, cleared, refused, reports.value),
            )
        }

    @Test
    fun `an identity a launch could not use is not reported once a pairing came while it ran`() =
        runTest {
            // It read the identity before the pairing replaced it.
            launchMs = 5_000
            next += { LaunchOutcome.IdentityUnusable }
            next += { LaunchOutcome.WirelessDebuggingOff }
            val auto = autoLaunch(FakeHelperPort())
            auto.start()
            auto.requestLaunch()
            advanceTimeBy(1_000)
            auto.paired()
            advanceTimeBy(4_000)
            runCurrent()
            val late = reports.value
            val ended = rounds.value
            // The launch the pairing asked for: the interval after the first start, then 5 s.
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(
                listOf(null, 0L, LaunchReport(LaunchKind.WIRELESS_DEBUGGING_OFF, INTERVAL_MS + 5_000, 1, 0)),
                listOf(late, ended, reports.value),
            )
            assertEquals(2, launches)
        }

    @Test
    fun `nothing is reported before the first launch`() =
        runTest {
            autoLaunch(FakeHelperPort()).start()
            runCurrent()
            assertNull(reports.value)
        }

    /** A launch whose helper hands off at once and dies [DIES_AFTER_MS] later, inside the window. */
    private fun TestScope.diesSoon(helper: FakeHelperPort): LaunchOutcome {
        helper.set(FakeHelperPort.connected())
        backgroundScope.launch {
            delay(DIES_AFTER_MS)
            helper.set(FakeHelperPort.died())
        }
        return LaunchOutcome.Launched(FakeHelperPort.connected().pid, PortSource.MDNS)
    }
}

private const val INTERVAL_MS = 10_000L

/** A documentation address (RFC 5737) with a port, as an exception's message may hold one. */
private const val ADDRESS = "192.0.2.7:37000"

/** Stands for what the Keystore may put in a failure's message. */
private const val KEYSTORE_TEXT = "user_0_keystore_alias_marker"
private const val DIES_AFTER_MS = 2_000L
