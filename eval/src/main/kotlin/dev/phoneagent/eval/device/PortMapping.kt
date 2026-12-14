package dev.phoneagent.eval.device

/** A port a batch maps: the device's to the computer's ([Direction.REVERSE]), or back ([Direction.FORWARD]). */
internal data class PortMapping(
    val direction: Direction,
    val port: Int,
) {
    /** Which way a port is mapped. */
    enum class Direction {
        /** `adb reverse`: the device's port reaches the computer's. */
        REVERSE,

        /** `adb forward`: the computer's port reaches the device's. */
        FORWARD,
    }

    /** The mapping in words. */
    val what: String
        get() =
            when (direction) {
                Direction.REVERSE -> "the device's port $port reversed"
                Direction.FORWARD -> "the computer's port $port forwarded"
            }
}

/**
 * Whether [mapping] is listed as a batch on [serial] made it (`true`), not listed (`false`), or
 * listed otherwise (`null`): reaching another port, or, for a forward, on another device.
 */
internal fun stillMapped(
    adb: Adb,
    mapping: PortMapping,
    serial: String,
): Boolean? {
    val reverse = mapping.direction == PortMapping.Direction.REVERSE
    val listed = listedMappings(adb.text(if (reverse) ReverseList else ForwardList)).filter { it.from == mapping.port }
    return when {
        listed.isEmpty() -> false
        listed.size == 1 && listed.single().to == mapping.port && (reverse || listed.single().device == serial) -> true
        else -> null
    }
}

/**
 * The mappings [ReverseList] or [ForwardList] prints, one a line `<device> <from> <to>`: each
 * [ListedMapping.from] and [ListedMapping.to] a port when it is `tcp:<port>`, else `null`. A line of
 * fewer fields is none.
 */
internal fun listedMappings(output: String): List<ListedMapping> =
    output
        .lineSequence()
        .mapNotNull { line ->
            val fields = line.split(' ', '\t').filter { it.isNotEmpty() }
            if (fields.size < MAPPING_FIELDS) {
                null
            } else {
                ListedMapping(fields[0], tcpPort(fields[1]), tcpPort(fields[2]))
            }
        }.toList()

/** A mapping as `--list` prints it: on [device], the port [from] reaching the port [to]. */
internal data class ListedMapping(
    val device: String,
    val from: Int?,
    val to: Int?,
)

private fun tcpPort(field: String): Int? =
    field.takeIf { it.startsWith(PORT_PREFIX) }?.removePrefix(PORT_PREFIX)?.toIntOrNull()

private const val MAPPING_FIELDS = 3
private const val PORT_PREFIX = "tcp:"
