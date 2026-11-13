package dev.phoneagent.app.adapters.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Log
import android.view.Surface
import androidx.core.graphics.createBitmap
import dev.phoneagent.core.ExcludeFromCoverage
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteBuffer

/**
 * The frames of one agent display (WP14 D1): the helper's virtual display draws into [surface].
 * Of the images [queue] hands over only the newest is held, each older one closed as soon as a
 * newer one comes; pixels are copied only when [capture] asks for them, with [copy] (a bitmap of
 * [bitmapOf] but in tests).
 *
 * Threading: [queue] calls back on its own thread; [capture] and [close] may be called from any
 * other. An image closed under that thread (the queue going) is no frame: what is held, or the
 * wait for the first one, stays.
 */
internal class FrameSource(
    private val queue: FrameQueue,
    private val copy: (FrameImage) -> Bitmap = ::bitmapOf,
) : AutoCloseable {
    private val lock = Any()
    private var held: FrameImage? = null
    private var closed = false
    private val first = CompletableDeferred<Unit>()

    /** Where the display draws; handed to the helper's `createDisplay`. */
    val surface: Surface get() = queue.surface

    init {
        queue.onFrame(::take)
    }

    private fun take() {
        val newest =
            try {
                queue.latest()
            } catch (closedMeanwhile: IllegalStateException) {
                // The reader or the image was closed while it was taken: the display is going.
                Log.d(TAG, "no frame: ${closedMeanwhile.message}")
                null
            } ?: return
        val older =
            synchronized(lock) {
                if (closed) {
                    newest
                } else {
                    held.also { held = newest }
                }
            }
        older?.close()
        first.complete(Unit)
    }

    /**
     * The newest frame as a software bitmap of the display's size that the caller owns, waiting for
     * the first one when none came yet (the caller bounds the wait, as for any screenshot). Once
     * closed it is [Screenshot.Failed] with `ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY`: the display
     * is gone.
     */
    suspend fun capture(): Screenshot {
        first.await()
        return synchronized(lock) {
            val image = held
            if (closed || image == null) GONE else Screenshot.Captured(copy(image))
        }
    }

    /** Closes the held image and [queue]; frames that still come are closed at once. Idempotent. */
    override fun close() {
        val image =
            synchronized(lock) {
                closed = true
                held.also { held = null }
            }
        image?.close()
        first.complete(Unit)
        queue.close()
    }

    internal companion object {
        private const val TAG = "PhoneAgentFrames"
        private val GONE = Screenshot.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY)

        /** [image]'s pixels as an ARGB_8888 bitmap of its size ([pixelsOf]). */
        fun bitmapOf(image: FrameImage): Bitmap {
            val bitmap = createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(pixelsOf(image))
            return bitmap
        }

        /**
         * [image]'s pixels, row after row, `width` of them per row: the reader may pad each row to
         * `rowStride` bytes and leave the last row short. Read from the start of the buffer,
         * wherever its position is; the image's own buffer is left as it was.
         */
        fun pixelsOf(image: FrameImage): ByteBuffer {
            val rowBytes = image.width * image.pixelStride
            val source = image.buffer.duplicate()
            source.rewind()
            if (image.rowStride == rowBytes) return source
            val packed = ByteBuffer.allocate(rowBytes * image.height)
            for (row in 0 until image.height) {
                val start = row * image.rowStride
                source.limit(start + rowBytes)
                source.position(start)
                packed.put(source)
            }
            packed.rewind()
            return packed
        }
    }
}

/** Where [FrameSource] gets its images: an [ImageReader] on a device, a fake in tests. */
internal interface FrameQueue : AutoCloseable {
    /** The surface images are drawn into. */
    val surface: Surface

    /** Calls [listener] on the queue's own thread each time a new image may be waiting. */
    fun onFrame(listener: () -> Unit)

    /**
     * The newest image waiting, the older waiting ones closed; `null` when none is. Throws
     * IllegalStateException for an image closed while it was taken.
     */
    fun latest(): FrameImage?
}

/** One RGBA_8888 image: [width] x [height] pixels, rows [rowStride] bytes apart in [buffer]. */
internal interface FrameImage : AutoCloseable {
    val width: Int
    val height: Int
    val buffer: ByteBuffer
    val rowStride: Int
    val pixelStride: Int
}

/**
 * [FrameQueue] over an [ImageReader] of [width] x [height] RGBA_8888 images, at most two held:
 * the newest one [FrameSource] keeps and the one being taken.
 *
 * Every reader call runs on [handler]'s thread: the listener, and [close], posted there (closing
 * the reader closes every image taken from it, so a close from another thread could close one the
 * listener is reading). With one image held, `acquireLatestImage` has room for one more only: it
 * takes the oldest image waiting, not the newest. Each image brings its own callback, so the one
 * held is the newest again once the thread has caught up (a frame or so); a third image, about
 * 10 MB at 1080x2340, was not worth it.
 */
@ExcludeFromCoverage(
    reason =
        "Robolectric's ImageReader gives images without planes (legacy) or loops (native graphics); " +
            "its calls run on the frame thread only, close posted there; checked on the device " +
            "(WP14 B scenario 3)",
)
internal class ImageReaderFrames(
    width: Int,
    height: Int,
    private val handler: Handler,
) : FrameQueue {
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)

    override val surface: Surface get() = reader.surface

    override fun onFrame(listener: () -> Unit) {
        reader.setOnImageAvailableListener({ listener() }, handler)
    }

    override fun latest(): FrameImage? = reader.acquireLatestImage()?.let(::ImageFrame)

    override fun close() {
        // A thread that already quit runs no listener either: closed here then.
        if (!handler.post { reader.close() }) reader.close()
    }

    private class ImageFrame(
        private val image: Image,
    ) : FrameImage {
        private val plane = image.planes[0]
        override val width: Int get() = image.width
        override val height: Int get() = image.height
        override val buffer: ByteBuffer get() = plane.buffer
        override val rowStride: Int get() = plane.rowStride
        override val pixelStride: Int get() = plane.pixelStride

        override fun close() {
            image.close()
        }
    }

    private companion object {
        const val MAX_IMAGES = 2
    }
}

/**
 * [host] with the screenshots of [displayId] taken from [frames] instead of the accessibility
 * service (D1). Window screenshots, the FLAG_SECURE check, stay the service's.
 */
internal class FramedHost(
    private val host: ScreenHost,
    private val displayId: Int,
    private val frames: FrameSource,
) : ScreenHost by host {
    override suspend fun screenshot(displayId: Int): Screenshot =
        if (displayId == this.displayId) frames.capture() else host.screenshot(displayId)
}
