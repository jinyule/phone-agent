package dev.phoneagent.app.model.credential

import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.Paths
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider

/**
 * A directory whose listing returns one file that is not a stored key, then fails, as a `readdir`
 * failing part way does: [java.nio.file.Files.newDirectoryStream] opens it, and its iterator throws
 * a [DirectoryIteratorException]. Nothing else can be done with it.
 */
internal class ListingFailsPartWay : File("listing-fails-part-way") {
    override fun toPath(): Path =
        object : Path by Paths.get(name) {
            override fun getFileSystem(): FileSystem = ListingFileSystem
        }
}

private object ListingFileSystem : FileSystem() {
    override fun provider(): FileSystemProvider = ListingProvider

    override fun close() = Unit

    override fun isOpen(): Boolean = true

    override fun isReadOnly(): Boolean = true

    override fun getSeparator(): String = "/"

    override fun getRootDirectories(): Iterable<Path> = unexpected()

    override fun getFileStores(): Iterable<FileStore> = unexpected()

    override fun supportedFileAttributeViews(): Set<String> = unexpected()

    override fun getPath(
        first: String,
        vararg more: String,
    ): Path = unexpected()

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = unexpected()

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = unexpected()

    override fun newWatchService(): WatchService = unexpected()
}

private object ListingProvider : FileSystemProvider() {
    override fun newDirectoryStream(
        dir: Path,
        filter: DirectoryStream.Filter<in Path>,
    ): DirectoryStream<Path> =
        object : DirectoryStream<Path> {
            override fun close() = Unit

            override fun iterator(): MutableIterator<Path> =
                object : MutableIterator<Path> {
                    private var returned = false

                    override fun hasNext(): Boolean {
                        if (returned) throw DirectoryIteratorException(IOException("synthetic listing failure"))
                        return true
                    }

                    override fun next(): Path {
                        check(!returned) { "one entry only" }
                        returned = true
                        return Paths.get("notes.txt")
                    }

                    override fun remove(): Unit = unexpected()
                }
        }

    override fun getScheme(): String = "listing-fails-part-way"

    override fun newFileSystem(
        uri: URI,
        env: MutableMap<String, *>,
    ): FileSystem = unexpected()

    override fun getFileSystem(uri: URI): FileSystem = unexpected()

    override fun getPath(uri: URI): Path = unexpected()

    override fun newByteChannel(
        path: Path,
        options: MutableSet<out OpenOption>,
        vararg attrs: FileAttribute<*>,
    ): SeekableByteChannel = unexpected()

    override fun createDirectory(
        dir: Path,
        vararg attrs: FileAttribute<*>,
    ): Unit = unexpected()

    override fun delete(path: Path): Unit = unexpected()

    override fun copy(
        source: Path,
        target: Path,
        vararg options: CopyOption,
    ): Unit = unexpected()

    override fun move(
        source: Path,
        target: Path,
        vararg options: CopyOption,
    ): Unit = unexpected()

    override fun isSameFile(
        path: Path,
        path2: Path,
    ): Boolean = unexpected()

    override fun isHidden(path: Path): Boolean = unexpected()

    override fun getFileStore(path: Path): FileStore = unexpected()

    override fun checkAccess(
        path: Path,
        vararg modes: AccessMode,
    ): Unit = unexpected()

    override fun <V : FileAttributeView> getFileAttributeView(
        path: Path,
        type: Class<V>,
        vararg options: LinkOption,
    ): V = unexpected()

    override fun <A : BasicFileAttributes> readAttributes(
        path: Path,
        type: Class<A>,
        vararg options: LinkOption,
    ): A = unexpected()

    override fun readAttributes(
        path: Path,
        attributes: String,
        vararg options: LinkOption,
    ): MutableMap<String, Any> = unexpected()

    override fun setAttribute(
        path: Path,
        attribute: String,
        value: Any?,
        vararg options: LinkOption,
    ): Unit = unexpected()
}

private fun unexpected(): Nothing = throw UnsupportedOperationException("not part of listing this directory")
