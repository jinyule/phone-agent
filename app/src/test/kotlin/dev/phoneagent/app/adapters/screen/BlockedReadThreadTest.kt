package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** How long the caller waits for the snapshot, in real time. */
private const val CALLER_MS = 300L

/** How long the blocked window query waits for its latch at most: what the call takes unless given up. */
private const val LATCH_MS = 10_000L

/** By when the caller has the call back once it stopped waiting: well under [LATCH_MS]. */
private const val BACK_WITHIN_MS = 2_000L

/** The whole cell's limit, in real time. */
private const val CELL_MS = 20_000L

/**
 * A window query that really blocks a thread of the port's I/O (on a latch) holds no caller: a
 * snapshot whose caller stops waiting ends then, in real time, while the query is still blocked.
 * The query is let go at the end, whatever happened; it does not block for longer than
 * [LATCH_MS] either way, and the cell has [CELL_MS] in all.
 */
@RunWith(AndroidJUnit4::class)
class BlockedReadThreadTest {
    @Test
    fun aSnapshotBlockedOnAThreadEndsWhenItsCallerStopsWaiting() {
        val host = FakeHost()
        host.show(button("Close", Rect(0, 200, 1000, 300)))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Two threads, as the port's I/O has more than one: the call given up comes back on the
        // other while the query blocks the first.
        val executor = Executors.newFixedThreadPool(2)
        val port =
            AndroidScreen(
                surface = SurfaceRef(0, SurfaceKind.MAIN),
                connection = { host },
                system = TestSystem(),
                analyzer = RefDiffAnalyzer(),
                options = AndroidScreen.Options(io = executor.asCoroutineDispatcher()),
            )
        try {
            runBlocking {
                withTimeout(CELL_MS) {
                    assertEquals(SnapshotId("s1"), port.snapshot().id)
                    host.onWindows = {
                        host.onWindows = {}
                        entered.countDown()
                        release.await(LATCH_MS, TimeUnit.MILLISECONDS)
                    }
                    val mark = TimeSource.Monotonic.markNow()

                    val read = withTimeoutOrNull(CALLER_MS) { port.snapshot() }
                    val took = mark.elapsedNow()

                    assertNull(read)
                    assertEquals("the window query was made", 0L, entered.count)
                    assertTrue(
                        "back $took after the call, not once the query returned",
                        took < BACK_WITHIN_MS.milliseconds,
                    )
                    assertEquals("still blocked", 1L, release.count)
                }
            }
        } finally {
            release.countDown()
            port.close()
            executor.shutdown()
        }
    }
}
