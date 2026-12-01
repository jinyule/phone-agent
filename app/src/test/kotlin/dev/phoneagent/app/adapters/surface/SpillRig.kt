@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

/**
 * The agent display [AGENT] with its [SpillWatch] over fakes, for the spill tests: a fake helper,
 * a host whose taps the tests offer, the clock at [SINCE] until a test moves it, [inner] under the
 * watch; helper calls run in the test's virtual time.
 */
internal class SpillRig {
    val helper = FakeHelperCore()
    val host = FakeHost()
    val system = TestSystem().apply { now = SINCE }
    val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
    val inner = FakeAgentPort(AGENT)

    /** A new task of [CHAT] on top of the main display 300 ms into the watch: a spill. */
    val spill =
        MainArrival(
            7,
            CHAT,
            0,
            at = SINCE + 300,
            from = SpillJudge.NEW,
            sameTask = false,
            standard = true,
            now = 0,
            seq = 0,
        )

    val tap = UiAction.Tap(Target.Point(500, 500))

    /** The moves the helper was asked for, in order. */
    val moves: List<String> get() = helper.calls.filter { it.startsWith("moveTask") }

    /** The watch over [inner]; [connection] gives the accessibility service connected now ([host]). */
    fun watch(
        scope: TestScope,
        config: SurfaceConfig = SurfaceConfig(),
        connection: () -> ScreenHost? = { host },
    ): SpillWatch {
        inner.clock = { scope.testScheduler.currentTime }
        val options = SpillWatch.Options(config = config, io = StandardTestDispatcher(scope.testScheduler))
        return SpillWatch(inner, held, connection, system, options)
    }

    /** [arrival] is recorded by the helper, its task on top of the main display. */
    fun up(arrival: MainArrival) {
        helper.arrivals += arrival
        helper.top[FakeHelperCore.MAIN_DISPLAY] = arrival.taskId
    }

    /** The user taps the main display at [at], in [pkg]. */
    fun userTap(
        at: Long,
        pkg: String?,
    ) {
        host.userTaps.offer(A11yEvent(SpillJudge.MAIN, AccessibilityEvent.TYPE_VIEW_CLICKED, pkg, null, at = at))
    }

    companion object {
        const val AGENT = 11
        const val SINCE = 10_000L
        const val CHAT = "com.chat"
        const val MAIL = "com.mail"
        const val LATE_SPILL =
            "an app opened on the user's screen after the last action and was moved here; " +
                "nothing was done, observe first"
    }
}
