package dev.phoneagent.app.model.credential

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider

/** [recordFileBytes] against a file whose size changes between a size check and the read. */
class RecordFileBytesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun aFileThatGrowsAfterItsSizeWasTakenIsStillTooLong() {
        val small = temp.newFile("small").toPath()
        val grown = temp.newFile("grown").toPath()
        // One byte over what a record's file can be.
        RandomAccessFile(grown.toFile(), "rw").use { it.setLength(MAX_FILE_BYTES + 1L) }

        val read = runCatching { recordFileBytes(GrowingFile(small, grown).path()) }

        assertEquals(Result.success(null), read.map { it?.size })
    }

    @Test
    fun aFileFarLongerThanItWasIsReadOnceAndOnlyOneBytePastTheLimit() {
        val small = temp.newFile("small").toPath()
        val grown = temp.newFile("grown").toPath()
        RandomAccessFile(grown.toFile(), "rw").use { it.setLength(2L * MAX_FILE_BYTES) }
        val file = GrowingFile(small, grown)

        val read = runCatching { recordFileBytes(file.path()) }

        assertEquals(Result.success(null), read.map { it?.size })
        assertTrue("read ${file.bytesRead} bytes", file.bytesRead <= MAX_FILE_BYTES + 1)
        assertEquals(1, file.opens)
        assertEquals(0, file.attributeReads)
    }

    @Test
    fun aFileShorterThanItWasIsReadAsItIsNow() {
        val long = temp.newFile("long").toPath()
        RandomAccessFile(long.toFile(), "rw").use { it.setLength(2L * MAX_FILE_BYTES) }
        val short = temp.newFile("short").toPath()
        val content = byteArrayOf(1, 0, 2)
        Files.write(short, content)
        val file = GrowingFile(long, short)

        val read = runCatching { recordFileBytes(file.path()) }

        assertArrayEquals(content, read.getOrNull())
        assertEquals(1, file.opens)
    }

    /**
     * One file whose attributes are [before]'s and whose content is [after]'s. Counts the [opens],
     * the [bytesRead] through them and the [attributeReads].
     */
    private class GrowingFile(
        private val before: Path,
        private val after: Path,
    ) : FileSystemProvider() {
        private val fileSystem = OneFileSystem(this)
        var opens = 0
            private set
        var bytesRead = 0L
            private set
        var attributeReads = 0
            private set

        fun path(): Path =
            Proxy.newProxyInstance(Path::class.java.classLoader, arrayOf(Path::class.java)) { _, method, _ ->
                if (method.name == "getFileSystem") fileSystem else throw UnsupportedOperationException(method.name)
            } as Path

        override fun <A : BasicFileAttributes> readAttributes(
            path: Path,
            type: Class<A>,
            vararg options: LinkOption,
        ): A {
            attributeReads++
            return Files.readAttributes(before, type, *options)
        }

        override fun newInputStream(
            path: Path,
            vararg options: OpenOption,
        ): InputStream {
            opens++
            return object : FilterInputStream(Files.newInputStream(after, *options)) {
                override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = super.read(buffer, offset, length).also { if (it > 0) bytesRead += it }

                override fun skip(n: Long): Long = super.skip(n).also { bytesRead += it }
            }
        }

        override fun newByteChannel(
            path: Path,
            options: Set<OpenOption>,
            vararg attrs: FileAttribute<*>,
        ): SeekableByteChannel {
            opens++
            val channel = Files.newByteChannel(after, options, *attrs)
            return object : SeekableByteChannel by channel {
                override fun read(dst: ByteBuffer): Int = channel.read(dst).also { if (it > 0) bytesRead += it }
            }
        }

        override fun getScheme(): String = "growing"

        override fun newFileSystem(
            uri: URI,
            env: Map<String, *>,
        ): FileSystem = unsupported()

        override fun getFileSystem(uri: URI): FileSystem = unsupported()

        override fun getPath(uri: URI): Path = unsupported()

        override fun newDirectoryStream(
            dir: Path,
            filter: DirectoryStream.Filter<in Path>,
        ): DirectoryStream<Path> = unsupported()

        override fun createDirectory(
            dir: Path,
            vararg attrs: FileAttribute<*>,
        ): Unit = unsupported()

        override fun delete(path: Path): Unit = unsupported()

        override fun copy(
            source: Path,
            target: Path,
            vararg options: CopyOption,
        ): Unit = unsupported()

        override fun move(
            source: Path,
            target: Path,
            vararg options: CopyOption,
        ): Unit = unsupported()

        override fun isSameFile(
            path: Path,
            path2: Path,
        ): Boolean = unsupported()

        override fun isHidden(path: Path): Boolean = unsupported()

        override fun getFileStore(path: Path): FileStore = unsupported()

        override fun checkAccess(
            path: Path,
            vararg modes: AccessMode,
        ): Unit = unsupported()

        override fun <V : FileAttributeView> getFileAttributeView(
            path: Path,
            type: Class<V>,
            vararg options: LinkOption,
        ): V = unsupported()

        override fun readAttributes(
            path: Path,
            attributes: String,
            vararg options: LinkOption,
        ): Map<String, Any> = unsupported()

        override fun setAttribute(
            path: Path,
            attribute: String,
            value: Any,
            vararg options: LinkOption,
        ): Unit = unsupported()
    }

    private class OneFileSystem(
        private val provider: FileSystemProvider,
    ) : FileSystem() {
        override fun provider(): FileSystemProvider = provider

        override fun close() = Unit

        override fun isOpen(): Boolean = true

        override fun isReadOnly(): Boolean = true

        override fun getSeparator(): String = "/"

        override fun getRootDirectories(): Iterable<Path> = unsupported()

        override fun getFileStores(): Iterable<FileStore> = unsupported()

        override fun supportedFileAttributeViews(): Set<String> = setOf("basic")

        override fun getPath(
            first: String,
            vararg more: String,
        ): Path = unsupported()

        override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = unsupported()

        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = unsupported()

        override fun newWatchService(): WatchService = unsupported()
    }
}

private fun unsupported(): Nothing = throw UnsupportedOperationException()

/** Version byte, IV, the largest record, tag: the longest a record's file can be. */
private const val MAX_FILE_BYTES = 1 + 12 + MAX_RECORD_BYTES + 16
