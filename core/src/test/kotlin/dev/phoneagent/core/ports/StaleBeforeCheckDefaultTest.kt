package dev.phoneagent.core.ports

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.testing.FakeScreen
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** `ScreenPort.staleBeforeCheck` of a port that does not override it: it cannot tell. */
class StaleBeforeCheckDefaultTest {
    @Test
    fun `a port that does not override it cannot tell`() =
        runTest {
            val tap = UiAction.Tap(Target.Ref(ElementRef("e3")))
            assertNull(FakeScreen().staleBeforeCheck(tap, SnapshotId("s1"), SnapshotId("s1")))
        }
}
