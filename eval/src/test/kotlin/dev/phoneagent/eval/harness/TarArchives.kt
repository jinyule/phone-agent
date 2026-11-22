package dev.phoneagent.eval.harness

import java.io.ByteArrayOutputStream

// Tar archives as the phone's tar writes them, built byte by byte for the readers' tests.

/** A tar block. */
internal const val TAR_BLOCK = 512

/** The bytes a ustar header has for a name. */
internal const val TAR_NAME = 100

/** The magic of a POSIX ustar header, which has a name prefix. */
internal const val POSIX_MAGIC = "ustar"

/** The magic of a GNU header, which keeps times where POSIX has the prefix. */
internal const val GNU_MAGIC = "ustar "

/** [entries] and the two zero blocks that end an archive. */
internal fun tar(vararg entries: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    entries.forEach(out::write)
    out.write(ByteArray(2 * TAR_BLOCK))
    return out.toByteArray()
}

/** The GNU entry that gives the next entry its [name], past the header's 100 bytes. */
internal fun longName(name: String): ByteArray = entry("././@LongLink", 'L', data = name.toByteArray() + 0)

/** One entry: its header, with a valid checksum, and [data] padded to whole blocks. */
@Suppress("MagicNumber", "LongParameterList") // The header's offsets and widths; a parameter per field a test sets.
internal fun entry(
    name: String,
    type: Char = '0',
    data: ByteArray = ByteArray(0),
    prefix: String = "",
    magic: String = POSIX_MAGIC,
    size: String = data.size.toString(8),
): ByteArray {
    val header = ByteArray(TAR_BLOCK)

    fun put(
        at: Int,
        text: String,
    ) = text.toByteArray().copyInto(header, at)
    put(0, name.take(TAR_NAME))
    put(100, "0000644")
    put(124, size.padStart(11, '0'))
    put(156, type.toString())
    put(257, magic)
    if (magic == POSIX_MAGIC) put(263, "00")
    put(345, prefix)
    put(148, "        ")
    val sum = header.sumOf { it.toInt() and 0xFF }
    put(148, sum.toString(8).padStart(6, '0') + "${Char(0)} ")
    val padded = (data.size + TAR_BLOCK - 1) / TAR_BLOCK * TAR_BLOCK
    return header + data + ByteArray(padded - data.size)
}
