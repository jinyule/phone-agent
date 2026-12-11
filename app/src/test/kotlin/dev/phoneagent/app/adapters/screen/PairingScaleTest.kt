package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pairing and explaining a stale ref over reads of [LEVELS] × ([WIDE] + 1) nodes, about 200,000,
 * built directly rather than walked: each level a layout holding [WIDE] buttons and the next layout.
 * Both take time in step with the nodes: the whole test takes a second or so.
 *
 * [LIMIT_MS] bounds the time the whole test takes by the wall clock: building the three reads, carrying
 * the refs, both pairings, explaining the stale ref and the checks. It is there to flag a pass far out of
 * step with the nodes, such as one over a copy of the nodes for each node (some 4 × 10¹⁰ steps here),
 * which the counts of [LeftOutAncestorTest] do not see; how often each node is read is for those counts
 * to judge, not this limit. A machine that stalls or collects garbage for long enough trips it too.
 */
class PairingScaleTest {
    @Test(timeout = LIMIT_MS)
    fun pairingAndExplainingAStaleRefOverManyNodesEnds() {
        val planned = RefCarrier.carry(null, nodes("top"), lastUsed = 0).tree
        val deepest = planned.indices.last { planned[it].ref != null }
        val other = nodes("other")

        assertEquals(LEVELS * (WIDE + 1), planned.size)
        assertEquals(planned.indices.toList(), RefCarrier.pair(planned, nodes("top")).toList())
        assertEquals(StaleReason.NOT_FOUND, StaleReasons.of(deepest, planned, other, RefCarrier.pair(planned, other)))
    }

    /** The nodes of a read in reading order, the first layout of view id [top]. */
    private fun nodes(top: String): List<ReadNode> {
        val context = IdentityContext(IdentityContext.Scope.WINDOW, LabelKey.of(listOf("labels")))
        val nodes = ArrayList<ReadNode>(LEVELS * (WIDE + 1))
        var layout: Int? = null
        var elements = 0
        repeat(LEVELS) { level ->
            val id = if (level == 0) "$APP:id/$top" else null
            nodes += ReadNode(ElementIdentity(1, ElementRole.CONTAINER, id, null, context), null, layout, level, null)
            layout = nodes.lastIndex
            repeat(WIDE) { i ->
                val identity = ElementIdentity(1, ElementRole.BUTTON, null, "B$level-$i", context)
                nodes += ReadNode(identity, BUTTON_BOUNDS, layout, level + 1, elements++)
            }
        }
        return nodes
    }
}

private const val LEVELS = ScreenReader.MAX_DEPTH
private const val WIDE = 2_500
private val BUTTON_BOUNDS = Bounds(0, 0, 500, 30)

/** How long the whole test may take: far past the second or so it takes. */
private const val LIMIT_MS = 30_000L
