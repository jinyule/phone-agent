package dev.phoneagent.app.setup

import android.provider.Settings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/** [AccessibilityRepair] over settings in a map, in virtual time (design §4.3). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccessibilityRepairTest {
    private val config = SetupConfig()
    private val service = MutableStateFlow<Any?>(null)

    /** Each write as `time name=value`. */
    private val timeline = mutableListOf<String>()

    /** The put back, counted from 1, after which the system binds the service; none by default. */
    private var bindsOn = 0

    private fun TestScope.settings(list: String): MapSecureSettings {
        val settings = MapSecureSettings(LIST to list, ENABLED to "1")
        var putBack = 0
        settings.afterWrite = { name ->
            timeline += "${testScheduler.currentTime} $name=${settings.values[name]}"
            // A repair that does not stop fails here, not by running on.
            check(timeline.size <= MAX_WRITES) { "more than $MAX_WRITES writes" }
            if (name == LIST && AccessibilityList.contains(settings.values[LIST], PACKAGE, CLASS)) {
                putBack++
                if (putBack == bindsOn) service.value = Any()
            }
        }
        return settings
    }

    /** The user changes the list in the system settings at [at], to [change] of what it is then. */
    private fun TestScope.userChanges(
        settings: MapSecureSettings,
        at: Long,
        change: (List<String>) -> List<String>,
    ) {
        backgroundScope.launch {
            delay(at)
            settings.values[LIST] = change(settings.values.getValue(LIST).split(':')).joinToString(":")
        }
    }

    private fun repair(
        settings: SecureSettings,
        switch: () -> SwitchResult = AccessibilitySwitch(settings, PACKAGE, CLASS)::turnOn,
    ) = AccessibilityRepair(settings, PACKAGE, CLASS, switch, service, config)

    @Test
    fun `the first try takes ours out, waits, puts it back at the end, and the service is bound`() =
        runTest {
            bindsOn = 1
            val settings = settings("$OURS:a/.A")
            assertEquals(RepairResult.REPAIRED, repair(settings).repair())
            assertEquals(listOf("0 $LIST=a/.A", "${config.a11yRepairGapMs} $LIST=a/.A:$OURS"), timeline)
        }

    @Test
    fun `a try the system does not bind is followed by another, after the backoff`() =
        runTest {
            bindsOn = 2
            val settings = settings("$OURS:a/.A")
            assertEquals(RepairResult.REPAIRED, repair(settings).repair())
            val gap = config.a11yRepairGapMs
            val second = gap + config.a11yConnectTimeoutMs + config.a11yRepairBackoffMs
            assertEquals(
                listOf(
                    "0 $LIST=a/.A",
                    "$gap $LIST=a/.A:$OURS",
                    "$second $LIST=a/.A",
                    "${second + gap} $LIST=a/.A:$OURS",
                ),
                timeline,
            )
        }

    @Test
    fun `when no try binds it, it is stuck after the tries allowed, and the list is not written again`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            assertEquals(RepairResult.STUCK, repair(settings).repair())
            // Ours is listed, put back at the end by the last try; every other entry as it is.
            assertEquals("a/.A:$OURS", settings.values[LIST])
            // Out and back in, each try; nothing after.
            assertEquals(config.a11yRepairAttempts * 2, timeline.size)
        }

    @Test
    fun `a service the user turns off during the repair stays off once it is stuck`() =
        runTest {
            // Writing back the list as it was before the repair would turn b/.B on again.
            val settings = settings("$OURS:a/.A:b/.B")
            userChanges(settings, at = config.a11yRepairGapMs + 1) { list -> list - "b/.B" }
            assertEquals(RepairResult.STUCK, repair(settings).repair())
            assertEquals("a/.A:$OURS", settings.values[LIST])
        }

    @Test
    fun `a service the user turns on during the repair stays on once it is stuck`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            userChanges(settings, at = config.a11yRepairGapMs + 1) { list -> list + "c/.C" }
            assertEquals(RepairResult.STUCK, repair(settings).repair())
            assertEquals("a/.A:c/.C:$OURS", settings.values[LIST])
        }

    @Test
    fun `the user's list of other services made during the repair is the one it ends with`() =
        runTest {
            // During the repair the user turns a/.A off and b/.B on.
            val settings = settings("$OURS:a/.A")
            userChanges(settings, at = config.a11yRepairGapMs + 1) { listOf(OURS, "b/.B") }
            assertEquals(RepairResult.STUCK, repair(settings).repair())
            assertEquals("b/.B:$OURS", settings.values[LIST])
        }

    @Test
    fun `ours, turned off by the user during the last wait, is not put back with the user's other changes`() =
        runTest {
            // Put back and read back, then gone, is the user's doing.
            val settings = settings("$OURS:a/.A")
            val gap = config.a11yRepairGapMs
            val lastBack = gap + config.a11yConnectTimeoutMs + config.a11yRepairBackoffMs + gap
            userChanges(settings, at = lastBack + 1) { listOf("a/.A", "c/.C") }
            assertEquals(RepairResult.LEFT_OUT, repair(settings).repair())
            assertEquals("a/.A:c/.C", settings.values[LIST])
            assertEquals(config.a11yRepairAttempts * 2, timeline.size)
        }

    @Test
    fun `a repair cancelled with ours taken out puts ours back, and only ours`() =
        runTest {
            // Cancelled during the gap, after the user turned c/.C on.
            val settings = settings("$OURS:a/.A")
            val gap = config.a11yRepairGapMs
            userChanges(settings, at = gap / 2) { list -> list + "c/.C" }
            val repairing = launch { repair(settings).repair() }
            advanceTimeBy(gap / 2 + 1)
            repairing.cancel()
            runCurrent()
            assertEquals(true, repairing.isCancelled)
            assertEquals("a/.A:c/.C:$OURS", settings.values[LIST])
            assertEquals(listOf("0 $LIST=a/.A", "${gap / 2 + 1} $LIST=a/.A:c/.C:$OURS"), timeline)
        }

    @Test
    fun `a repair cancelled after a put back that was not kept puts ours back`() =
        runTest {
            // Ours is out by the repair's doing also across tries, in the backoff.
            val settings = settings("$OURS:a/.A")
            val repairing = launch { repair(settings) { SwitchResult.NOT_KEPT }.repair() }
            advanceTimeBy(config.a11yRepairGapMs + config.a11yRepairBackoffMs / 2)
            repairing.cancel()
            runCurrent()
            assertEquals("a/.A:$OURS", settings.values[LIST])
        }

    @Test
    fun `a put back refused on a cancel lets the cancellation go on, and only the failure's class is logged`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            val repairing = launch { repair(settings).repair() }
            advanceTimeBy(config.a11yRepairGapMs / 2)
            settings.refuse = true
            repairing.cancel()
            runCurrent()
            assertEquals(true, repairing.isCancelled)
            assertEquals("a/.A", settings.values[LIST])
            assertEquals(
                listOf("may not put the accessibility service back: java.lang.SecurityException"),
                ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg },
            )
        }

    @Test
    fun `a repair cancelled after ours is back does not put it back once the user turned it off`() =
        runTest {
            // During the wait for the bind, ours was put back and read back.
            val settings = settings("$OURS:a/.A")
            val gap = config.a11yRepairGapMs
            userChanges(settings, at = gap + 1) { list -> list - OURS }
            val repairing = launch { repair(settings).repair() }
            advanceTimeBy(gap + 2)
            repairing.cancel()
            runCurrent()
            assertEquals("a/.A", settings.values[LIST])
            assertEquals(2, timeline.size)
        }

    @Test
    fun `a service taken out meanwhile stays out`() =
        runTest {
            val settings = settings("a/.A:$OURS")
            // The user turns it off while the first try waits for the system.
            backgroundScope.launch {
                delay(config.a11yRepairGapMs + 1)
                settings.values[LIST] = "a/.A"
            }
            assertEquals(RepairResult.LEFT_OUT, repair(settings).repair())
            assertEquals("a/.A", settings.values[LIST])
            assertEquals(2, timeline.size)
        }

    @Test
    fun `a service taken out during the last wait stays out too, and the list is not put back`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            val gap = config.a11yRepairGapMs
            val lastBack = gap + config.a11yConnectTimeoutMs + config.a11yRepairBackoffMs + gap
            backgroundScope.launch {
                delay(lastBack + 1)
                settings.values[LIST] = "a/.A"
            }
            assertEquals(RepairResult.LEFT_OUT, repair(settings).repair())
            assertEquals("a/.A", settings.values[LIST])
            assertEquals(config.a11yRepairAttempts * 2, timeline.size)
        }

    @Test
    fun `without the permission it is refused, and only the failure's class is logged`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            settings.refuse = true
            assertEquals(RepairResult.REFUSED, repair(settings).repair())
            assertEquals("$OURS:a/.A", settings.values[LIST])
            assertEquals(
                listOf("may not repair the accessibility settings: java.lang.SecurityException"),
                ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg },
            )
        }

    @Test
    fun `putting it back refused is refused, and one not kept is a try that did not bind`() =
        runTest {
            val refused = settings("$OURS:a/.A")
            assertEquals(RepairResult.REFUSED, repair(refused) { SwitchResult.REFUSED }.repair())
            // As the list is: ours is out, and may not be written back.
            assertEquals("a/.A", refused.values[LIST])
            timeline.clear()
            val notKept = settings("$OURS:a/.A")
            var tries = 0
            val running =
                backgroundScope.async {
                    repair(notKept) {
                        // A repair that does not stop fails here, not by running on.
                        check(++tries <= MAX_WRITES) { "more than $MAX_WRITES put backs" }
                        SwitchResult.NOT_KEPT
                    }.repair()
                }
            // The tries allowed, each a gap, with a backoff between two: then it is over.
            val attempts = config.a11yRepairAttempts
            advanceTimeBy(attempts * config.a11yRepairGapMs + (attempts - 1) * config.a11yRepairBackoffMs)
            runCurrent()
            assertTrue("over once the tries allowed are", running.isCompleted)
            // Ours out once, then, as the put back was not kept, added back at the end of the list as it is.
            assertEquals(listOf(RepairResult.STUCK, attempts, 2), listOf(running.await(), tries, timeline.size))
            assertEquals("a/.A:$OURS", notKept.values[LIST])
        }

    @Test
    fun `a service the system binds before the first try is not taken out`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            service.value = Any()
            assertEquals(RepairResult.REPAIRED, repair(settings).repair())
            assertEquals(emptyList<String>(), timeline)
            assertEquals("$OURS:a/.A", settings.values[LIST])
        }

    @Test
    fun `a service the system binds during the backoff is not taken out again`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            val gap = config.a11yRepairGapMs
            val bindsAt = gap + config.a11yConnectTimeoutMs + config.a11yRepairBackoffMs / 2
            backgroundScope.launch {
                delay(bindsAt)
                service.value = Any()
            }
            assertEquals(RepairResult.REPAIRED, repair(settings).repair())
            // The first try only: out, then back at the end.
            assertEquals(listOf("0 $LIST=a/.A", "$gap $LIST=a/.A:$OURS"), timeline)
        }

    private companion object {
        const val PACKAGE = "dev.phoneagent.test"
        const val CLASS = "dev.phoneagent.test.Agent"
        const val OURS = "$PACKAGE/$CLASS"
        const val LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        const val ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
        const val MAX_WRITES = 20
    }
}
