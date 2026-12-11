package dev.phoneagent.app.adapters.surface

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenDiff
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiAction

/**
 * The agent display's own port: each action runs [during] and gives [done], whose screen `s1` is
 * read at FULL ([after] false: none); the screens it reads are `r1`, `r2` and so on. [calls]
 * lists what it was asked, with the id of each screen read; [planned] the screens each action was
 * planned and allowed on.
 */
internal class FakeAgentPort(
    displayId: Int,
) : ScreenPort {
    override val surface = SurfaceRef(displayId, SurfaceKind.AGENT)
    val calls = ArrayList<String>()
    val planned = ArrayList<Pair<SnapshotId?, SnapshotId?>>()
    var during: () -> Unit = {}
    var after = true
    var clock: () -> Long = { 0 }

    /** When the last screen was read. */
    var readAt = -1L
    private var reads = 0

    val done: ActionOutcome
        get() =
            ActionOutcome(
                ActionOutcome.Status.Ok,
                ActionOutcome.Effect.CHANGED,
                if (after) actionScreen else null,
                if (after) ScreenDiff(SnapshotId("s0")) else null,
            )

    private val actionScreen = screen("s1", SnapshotDetail.FULL)

    private fun screen(
        id: String,
        detail: SnapshotDetail,
    ) = ScreenSnapshot(
        SnapshotId(id),
        surface,
        "com.mail",
        null,
        emptyList(),
        null,
        TreeQuality.GOOD,
        emptySet(),
        id,
        detail,
    )

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot {
        val read = screen("r${++reads}", options.detail)
        readAt = clock()
        calls += "snapshot ${options.detail} ${read.id.value}"
        return read
    }

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome {
        planned += on to judged
        return acted("act")
    }

    override suspend fun launch(target: LaunchTarget): ActionOutcome = acted("launch")

    private fun acted(what: String): ActionOutcome {
        calls += what
        during()
        return done
    }

    override suspend fun frame(
        maxEdge: Int,
        som: Boolean,
    ): Frame? = null

    override suspend fun awaitChange(timeoutMs: Long): Boolean = false
}
