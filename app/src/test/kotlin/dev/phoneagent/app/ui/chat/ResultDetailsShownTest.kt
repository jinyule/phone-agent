package dev.phoneagent.app.ui.chat

import dev.phoneagent.app.task.PRODUCT_TOOLS
import dev.phoneagent.app.task.call
import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.AppCatalog
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.ToolInteraction
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.FramedSnapshot
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every detail a step card shows of a phase-1 screen tool's real result has a label: the result
 * fields core writes for each outcome of an action or a launch, and for an observation, are
 * labelled or hidden, so a field core adds later cannot reach the card as a raw key and value.
 */
class ResultDetailsShownTest {
    @Test
    fun everyDetailOfARealScreenResultIsLabelledOrHidden() =
        runTest {
            val after = ScriptedScreen.snapshotOf("s2")
            val statuses =
                listOf(Status.Ok, Status.Failed("x"), Status.Refused("x"), Status.OwnApp) +
                    ActionOutcome.StaleReason.entries.map { Status.StaleRef(it) } +
                    ActionOutcome.LaunchRefusal.entries.map { Status.LaunchRefused(it) }
            val calls =
                listOf(
                    call("c1", "phone_key", "key" to "back"),
                    call("c2", "phone_launch", "link" to "https://example.com/a"),
                )
            val keys = mutableSetOf<String>()
            val unlabelled = mutableListOf<String>()
            for (status in statuses) {
                for (shown in listOf(after, null)) {
                    for (made in calls) {
                        val screen =
                            ScriptedScreen(ScriptedScreen.snapshotOf("s1"))
                                .answers(ActionOutcome(status, Effect.UNKNOWN, shown))
                        unlabelled += shownUnlabelled(made, screen, keys).map { "${made.name} $status: $it" }
                    }
                }
            }
            val observe = call("c3", "phone_observe")
            unlabelled += shownUnlabelled(observe, ScriptedScreen(after), keys).map { "phone_observe: $it" }

            assertEquals(emptyList<String>(), unlabelled)
            assertTrue(keys.toString(), keys.containsAll(listOf("launchRefusal", "staleReason", "outcome", "quality")))
        }

    /**
     * The details [made]'s card shows of its real result on [screen] that have no label; every
     * key of the result goes to [keys].
     */
    private suspend fun shownUnlabelled(
        made: ToolCall,
        screen: ScreenPort,
        keys: MutableSet<String>,
    ): List<String> {
        val tool = requireNotNull(PRODUCT_TOOLS[made.name])
        val result = tool.execute(made, Context(screen))
        keys += result.details?.keys.orEmpty()
        return shownDetails(tool.presentResult(made, result, started = true).details)
            .filter { detailText(it.key) == null }
            .map { "${it.key}: ${it.value}" }
    }

    /** A call's context with [screen] and nothing else a screen tool would use. */
    private class Context(
        override val screen: ScreenPort,
    ) : ToolContext {
        override val taskId: TaskId = TaskId("task")
        override val sessionId: SessionId = SessionId("session")
        override val clock: Clock = Clock { 0L }
        override val interaction: ToolInteraction get() = error("screen tools do not ask the user")
        override val apps: AppCatalog? = null

        override suspend fun storeBlob(bytes: ByteArray): BlobRef = error("screen tools here store nothing")

        override suspend fun framedSnapshot(
            options: SnapshotOptions,
            maxEdge: Int,
            som: Boolean,
        ): FramedSnapshot = FramedSnapshot(screen.snapshot(options), frame = null)
    }
}
