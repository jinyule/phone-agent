package dev.phoneagent.eval.harness

/**
 * The regular files of the tar [archive] (what `tar -c` printed for [RunAsTar]) under [top], by
 * their path below it: `sessions/<id>/blobs/a.png` with [top] `sessions/<id>` is `blobs/a.png`.
 * Read in memory, nothing written. Only what the phone's tar writes is taken: ustar headers with a
 * valid checksum, regular files, directories, and GNU long names for paths past 100 bytes. Any other
 * entry (a link, a device), a path outside [top] or with `..`, a file named twice, or an archive cut
 * short is a [HarnessException] naming [what]; a link would let the phone write outside the run
 * directory.
 */
internal fun tarFiles(
    archive: ByteArray,
    top: String,
    what: String,
): Map<String, ByteArray> {
    val files = linkedMapOf<String, ByteArray>()
    var at = 0
    var longName: String? = null
    while (true) {
        val header = block(archive, at, what)
        if (header.all { it == ZERO }) return files
        val data = data(archive, at, header, what)
        val name = longName ?: headerName(header)
        longName = null
        when (header[TYPE].toInt().toChar()) {
            LONG_NAME -> {
                longName = data.decodeToString().trimEnd(NUL)
            }

            REGULAR, OLD_REGULAR -> {
                val path = below(name, top, what) ?: broken(what, "a file is not under $top")
                if (files.put(path, data) != null) broken(what, "it holds $path twice")
            }

            DIRECTORY -> {
                directory(name, top, what)
            }

            else -> {
                broken(what, "it holds an entry that is neither a file nor a directory")
            }
        }
        at += BLOCK + (data.size + BLOCK - 1) / BLOCK * BLOCK
    }
}

/** The data of the entry whose [header] is at [at], once its checksum is right and it is all there. */
private fun data(
    archive: ByteArray,
    at: Int,
    header: ByteArray,
    what: String,
): ByteArray {
    if (checksum(header) != octal(header, CHECKSUM, CHECKSUM_LENGTH, what)) broken(what, "an entry's checksum is wrong")
    val size = octal(header, SIZE, SIZE_LENGTH, what)
    val dataAt = at + BLOCK
    if (size > archive.size - dataAt) broken(what, "it is cut short")
    return archive.copyOfRange(dataAt, dataAt + size.toInt())
}

/** A directory entry [name]: [top] itself, or a directory under it. */
private fun directory(
    name: String,
    top: String,
    what: String,
) {
    val path = name.trimEnd('/')
    if (path != top) below(path, top, what) ?: broken(what, "a directory is not under $top")
}

/** [name] below [top], `null` when it is not under it; a path with an empty, `.` or `..` part is broken. */
private fun below(
    name: String,
    top: String,
    what: String,
): String? {
    val parts = name.split('/')
    if (parts.any { it.isEmpty() || it == "." || it == ".." }) broken(what, "it holds a path that is not plain")
    return name.removePrefix("$top/").takeIf { name.startsWith("$top/") }
}

private fun block(
    archive: ByteArray,
    at: Int,
    what: String,
): ByteArray {
    if (at + BLOCK > archive.size) broken(what, "it is cut short")
    return archive.copyOfRange(at, at + BLOCK)
}

private fun headerName(header: ByteArray): String {
    val name = field(header, NAME, NAME_LENGTH)
    // POSIX ustar ("ustar" and a NUL) has a prefix; GNU tar ("ustar" and a space) keeps times there.
    val prefix = if (field(header, MAGIC, MAGIC_LENGTH) == USTAR) field(header, PREFIX, PREFIX_LENGTH) else ""
    return if (prefix.isEmpty()) name else "$prefix/$name"
}

private fun field(
    header: ByteArray,
    at: Int,
    length: Int,
): String {
    val bytes = header.copyOfRange(at, at + length)
    val end = bytes.indexOf(ZERO).let { if (it < 0) length else it }
    return bytes.copyOf(end).decodeToString()
}

private fun octal(
    header: ByteArray,
    at: Int,
    length: Int,
    what: String,
): Long {
    val text = field(header, at, length).trim(' ', NUL)
    if (text.isEmpty() || text.any { it !in '0'..'7' }) broken(what, "an entry's header is not ustar")
    return text.toLong(OCTAL)
}

private fun checksum(header: ByteArray): Long =
    header.indices.sumOf { i ->
        if (i in
            CHECKSUM until CHECKSUM + CHECKSUM_LENGTH
        ) {
            SPACE
        } else {
            header[i].toLong() and BYTE
        }
    }

private fun broken(
    what: String,
    problem: String,
): Nothing = throw HarnessException("the tar of $what is not what the phone's tar writes: $problem")

private const val BLOCK = 512
private const val NAME = 0
private const val NAME_LENGTH = 100
private const val SIZE = 124
private const val SIZE_LENGTH = 12
private const val CHECKSUM = 148
private const val CHECKSUM_LENGTH = 8
private const val TYPE = 156
private const val MAGIC = 257
private const val MAGIC_LENGTH = 6
private const val PREFIX = 345
private const val PREFIX_LENGTH = 155
private const val USTAR = "ustar"
private const val OCTAL = 8
private const val SPACE = 32L
private const val BYTE = 0xFFL
private const val ZERO: Byte = 0
private const val NUL = '\u0000'
private const val REGULAR = '0'
private const val OLD_REGULAR = NUL
private const val DIRECTORY = '5'
private const val LONG_NAME = 'L'
