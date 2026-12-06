package dev.phoneagent.app.adapters.screen

import android.graphics.SurfaceTexture
import android.view.Surface
import java.nio.ByteBuffer

/**
 * An RGBA image whose pixel (x, y) is the grey [shade] of x and y, rows [rowStride] bytes apart;
 * the padding after each row is [PADDING], and with [shortLastRow] the buffer ends at the last pixel.
 */
internal class FakeFrameImage(
    override val width: Int,
    override val height: Int,
    override val rowStride: Int = width * 4,
    shortLastRow: Boolean = false,
    private val base: Int = 0,
) : FrameImage {
    var closed = false
    override val pixelStride: Int = 4
    override val buffer: ByteBuffer =
        ByteBuffer.allocate(rowStride * (height - 1) + if (shortLastRow) width * 4 else rowStride)

    init {
        for (i in 0 until buffer.capacity()) buffer.put(i, PADDING)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = y * rowStride + x * 4
                val grey = shade(x, y).toByte()
                for (channel in 0..2) buffer.put(at + channel, grey)
                buffer.put(at + 3, OPAQUE)
            }
        }
        // The reader hands the plane over positioned anywhere; a copy must not depend on it.
        buffer.position(buffer.capacity() / 2)
    }

    fun shade(
        x: Int,
        y: Int,
    ): Int = base + y * 16 + x

    override fun close() {
        closed = true
    }

    private companion object {
        const val PADDING: Byte = 0x55
        const val OPAQUE: Byte = -1
    }
}

/** A queue that, like `ImageReader.acquireLatestImage`, closes every waiting image but the newest. */
internal class FakeFrameQueue : FrameQueue {
    private val waiting = ArrayList<FakeFrameImage>()
    private var listener: (() -> Unit)? = null
    var closed = false

    /**
     * Whether the reader was closed under the frame thread: [latest] then closes what is waiting
     * and throws IllegalStateException, as `Image.getPlanes` does on an image closed meanwhile.
     */
    var closedUnder = false

    override val surface: Surface by lazy { Surface(SurfaceTexture(0)) }

    override fun onFrame(listener: () -> Unit) {
        this.listener = listener
    }

    override fun latest(): FrameImage? {
        if (closedUnder) {
            waiting.forEach { it.close() }
            waiting.clear()
            error("Image is already closed")
        }
        val newest = waiting.removeLastOrNull()
        waiting.forEach { it.close() }
        waiting.clear()
        return newest
    }

    /** Queues [images] and tells the listener, as a frame arriving does. */
    fun deliver(vararg images: FakeFrameImage) {
        waiting += images
        checkNotNull(listener) { "nobody listens to this queue" }()
    }

    /** Runs at the first [close], as the reader is closed. */
    var onClose: () -> Unit = {}

    override fun close() {
        closed = true
        onClose.also { onClose = {} }()
    }
}
