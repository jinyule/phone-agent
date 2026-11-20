package dev.phoneagent.app.setup

import android.provider.Settings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
    fun `when no try binds it, it is stuck after the tries allowed, and the list is as it was`() =
        runTest {
            val settings = settings("$OURS:a/.A")
            assertEquals(RepairResult.STUCK, repair(settings).repair())
            assertEquals("$OURS:a/.A", settings.values[LIST])
            // Out and back in, each try, then the list as it was.
            assertEquals(config.a11yRepairAttempts * 2 + 1, timeline.size)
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
            timeline.clear()
            val notKept = settings("$OURS:a/.A")
            var tries = 0
            val result =
                repair(notKept) {
                    tries++
                    SwitchResult.NOT_KEPT
                }.repair()
            assertEquals(listOf(RepairResult.STUCK, config.a11yRepairAttempts), listOf(result, tries))
            assertEquals("$OURS:a/.A", notKept.values[LIST])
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
