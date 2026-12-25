package dev.phoneagent.eval.device

/**
 * The width and height in pixels `wm size` printed: the override's when one is set, else the
 * physical size.
 */
internal fun displaySize(output: String): Pair<Int, Int> {
    val sizes = DISPLAY_SIZE.findAll(output).associate { it.groupValues[1] to it }
    val (_, width, height) =
        (sizes[OVERRIDE] ?: sizes[PHYSICAL])?.destructured ?: throw AdbException("wm size printed no size")
    return width.toInt() to height.toInt()
}

/** The density `wm density` printed: the override's when one is set, else the physical density. */
internal fun displayDensity(output: String): Int {
    val densities = DISPLAY_DENSITY.findAll(output).associate { it.groupValues[1] to it.groupValues[2] }
    return (densities[OVERRIDE] ?: densities[PHYSICAL])?.toInt() ?: throw AdbException("wm density printed no density")
}

/**
 * The version name `dumpsys package` printed for [pkg]: the first, the installed version's (that of
 * the system image an update replaced comes after it).
 */
internal fun packageVersion(
    output: String,
    pkg: String,
): String =
    VERSION_NAME.find(output)?.groupValues?.get(1) ?: throw AdbException("dumpsys package $pkg printed no versionName")

private const val OVERRIDE = "Override"
private const val PHYSICAL = "Physical"
private val DISPLAY_SIZE = Regex("(?m)^($PHYSICAL|$OVERRIDE) size: ([0-9]{1,5})x([0-9]{1,5})\\s*$")
private val DISPLAY_DENSITY = Regex("(?m)^($PHYSICAL|$OVERRIDE) density: ([0-9]{1,4})\\s*$")
private val VERSION_NAME = Regex("(?m)^\\s*versionName=(\\S.*?)\\s*$")
