package dev.phoneagent.app.service

import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.MainArrival

/** A new accessibility service connection, in place of any before it. */
internal fun connectedHost(): FakeHost {
    AgentAccessibility.host.value?.let(AgentAccessibility::detach)
    return FakeHost().also(AgentAccessibility::attach)
}

/**
 * Whether this host takes an arrival of [app] at [at] (the [seq]-th of [helper]) for one of this
 * app's starts for the user, as a watch of the main display asks.
 */
internal fun FakeHost.vouchesFor(
    app: String,
    at: Long,
    seq: Long,
    helper: HelperCore,
): Boolean {
    val arrival =
        MainArrival(
            1,
            app,
            0,
            at = at,
            from = SpillJudge.NEW,
            sameTask = false,
            standard = true,
            now = 0,
            seq = seq,
        )
    return userTaps.launchedForUser(arrival, helper, SurfaceConfig().ownLaunchValidMs)
}
