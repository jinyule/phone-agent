package dev.phoneagent.core.replay

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.testing.PortTexts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The port's reasons the authored fixtures recorded are the ones [PortTexts] holds now. Replay
 * serves a fixture's recorded device facts, so a change to [PortTexts] (and to the app's text
 * with it) leaves the replays green until the scenarios are recorded again; this fails first.
 */
class FixturePortTextsTest {
    @Test
    fun `every port action of the fixtures that script the port's reasons gives the reason PortTexts holds`() {
        assumeTrue(SnapshotMode.current() == SnapshotMode.REPLAY, "record writes them")

        val acted =
            listOf("own-app-refused", "swipe-sampled-slower").associateWith { name ->
                ReplayFiles
                    .load(SnapshotMode.fixtures.resolve(name))
                    .log.records
                    .map { it.event }
                    .filterIsInstance<ScreenActed>()
                    .map { "${it.action::class.simpleName} ${it.outcome.status}" }
            }

        assertEquals(
            mapOf(
                "own-app-refused" to listOf("Key ${ActionOutcome.Status.Refused(PortTexts.OWN_SCREENS)}"),
                "swipe-sampled-slower" to
                    listOf(
                        "Swipe ${ActionOutcome.Status.Failed(PortTexts.SAMPLED_SLOWER)}",
                        "Swipe ${ActionOutcome.Status.Ok}",
                    ),
            ),
            acted,
            "record the scenarios again after PortTexts changed (-PsessionSnapshot=record)",
        )
    }
}
