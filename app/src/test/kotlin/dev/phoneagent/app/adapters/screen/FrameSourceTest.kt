@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/** Agent-display frames from the helper's virtual display (WP14 D1, design §3.4). */
@RunWith(AndroidJUnit4::class)
class FrameSourceTest {
    private val queue = FakeFrameQueue()
    private val copied = ArrayList<FrameImage>()
    private val source =
        FrameSource(queue) { image ->
            copied += image
            Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        }

    private fun bytesOf(buffer: ByteBuffer): List<Int> =
        (buffer.position() until buffer.limit()).map { buffer.get(it).toInt() and 0xFF }

    /** [image]'s pixels as RGBA bytes, row after row, without padding. */
    private fun expected(image: FakeFrameImage): List<Int> =
        (0 until image.height).flatMap { y ->
            (0 until image.width).flatMap { x -> image.shade(x, y).let { listOf(it, it, it, 0xFF) } }
        }

    @Test
    fun aFrameWithPaddedRowsIsPackedWithoutThePadding() {
        // Rows of 3 pixels padded to 5; a reader may also leave the last row unpadded.
        val wrong = ArrayList<String>()
        for (short in listOf(false, true)) {
            val image = FakeFrameImage(width = 3, height = 4, rowStride = 5 * 4, shortLastRow = short)
            val position = image.buffer.position()

            val packed = FrameSource.pixelsOf(image)

            if (bytesOf(packed) != expected(image)) wrong += "short last row $short: ${bytesOf(packed)}"
            if (image.buffer.position() != position) wrong += "short last row $short: the image's buffer moved"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aFrameWithoutPaddingIsPackedAsItIsFromItsStart() {
        val image = FakeFrameImage(width = 4, height = 3)

        assertEquals(expected(image), bytesOf(FrameSource.pixelsOf(image)))
    }

    @Test
    fun aCaptureIsABitmapOfTheFramesSizeThatTheCallerOwns() =
        runTest {
            val real = FrameSource(queue)
            queue.deliver(FakeFrameImage(width = 3, height = 4, rowStride = 5 * 4))

            val one = (real.capture() as Screenshot.Captured).bitmap
            val two = (real.capture() as Screenshot.Captured).bitmap
            one.recycle()

            assertEquals(listOf(3, 4, Bitmap.Config.ARGB_8888), listOf(two.width, two.height, two.config))
            assertNotSame(one, two)
            assertFalse(two.isRecycled)
        }

    @Test
    fun onlyTheNewestImageIsHeldAndEachOlderOneIsClosedAtOnce() =
        runTest {
            val first = FakeFrameImage(2, 2, base = 0)
            val second = FakeFrameImage(2, 2, base = 100)
            val third = FakeFrameImage(2, 2, base = 200)

            queue.deliver(first)
            queue.deliver(second, third)
            source.capture()

            assertTrue("replaced by a newer one", first.closed)
            assertTrue("never the newest", second.closed)
            assertSame(third, copied.single())
            assertFalse("a capture copies, it does not take the image", third.closed)
        }

    @Test
    fun aCaptureBeforeTheFirstFrameWaitsForIt() =
        runTest {
            val shot = async { source.capture() }
            runCurrent()
            assertFalse("no frame yet", shot.isCompleted)

            val image = FakeFrameImage(2, 2)
            queue.deliver(image)

            assertTrue(shot.await() is Screenshot.Captured)
            assertSame(image, copied.single())
        }

    @Test
    fun onceClosedTheDisplayIsGoneAndFramesStillComingAreClosed() =
        runTest {
            val unfed = FrameSource(FakeFrameQueue())
            val pending = async { unfed.capture() }
            runCurrent()
            val held = FakeFrameImage(2, 2)
            queue.deliver(held)

            source.close()
            source.close()
            unfed.close()
            val late = FakeFrameImage(2, 2)
            queue.deliver(late)

            assertTrue(held.closed)
            assertTrue(late.closed)
            assertTrue(queue.closed)
            assertEquals(GONE, source.capture())
            assertEquals("a capture still waiting for the first frame", GONE, pending.await())
            assertEquals(emptyList<FrameImage>(), copied)
        }

    @Test
    fun anImageClosedUnderTheFrameThreadIsNoFrame() =
        runTest {
            // WP14 r1 B-S5: the frame thread must not throw; the frame held, or the wait, stays.
            val unfedQueue = FakeFrameQueue()
            val unfed = FrameSource(unfedQueue)
            val pending = async { unfed.capture() }
            runCurrent()
            unfedQueue.closedUnder = true
            unfedQueue.deliver(FakeFrameImage(2, 2))
            runCurrent()
            val stillWaiting = !pending.isCompleted
            pending.cancel()
            val held = FakeFrameImage(2, 2)
            queue.deliver(held)
            queue.closedUnder = true
            queue.deliver(FakeFrameImage(2, 2))

            assertTrue("no first frame yet", stillWaiting)
            assertTrue(source.capture() is Screenshot.Captured)
            assertSame(held, copied.single())
            assertFalse(held.closed)
        }

    @Test
    fun theAgentDisplaysScreenshotsComeFromItsFramesAndEveryOtherOneFromTheService() =
        runTest {
            val host = FakeHost()
            val service = Screenshot.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
            host.shot = service
            host.takeWindowShot = { Screenshot.Secure }
            val image = FakeFrameImage(2, 2)
            queue.deliver(image)
            val framed = FramedHost(host, displayId = AGENT_DISPLAY, frames = source)

            val agent = framed.screenshot(AGENT_DISPLAY)

            assertTrue(agent is Screenshot.Captured)
            assertSame(image, copied.single())
            assertEquals(service, framed.screenshot(0))
            assertEquals("the FLAG_SECURE check stays the service's", Screenshot.Secure, framed.windowScreenshot(1))
        }

    private companion object {
        const val AGENT_DISPLAY = 11
        val GONE = Screenshot.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY)
    }
}
