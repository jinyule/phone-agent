package dev.phoneagent.app.setup

/**
 * `enabled_accessibility_services`, read as the system reads it: names separated by `:`, each
 * `package/class`, where a class that starts with `.` is in the package. Nothing is trimmed, as the
 * system trims nothing. Changes keep every other entry as it is, in its place, one this cannot read
 * too (design §4.1): only our own entry is added or taken out.
 */
internal object AccessibilityList {
    /** Whether [setting] (`null` when unset) names the class [className] of [packageName]. */
    fun contains(
        setting: String?,
        packageName: String,
        className: String,
    ): Boolean = entries(setting).any { names(it, packageName, className) }

    /**
     * [setting] with the class [className] of [packageName] added at the end, in full; `null` when
     * it names that class already, in either form, and there is nothing to write.
     */
    fun withService(
        setting: String?,
        packageName: String,
        className: String,
    ): String? =
        if (contains(setting, packageName, className)) {
            null
        } else {
            listOfNotNull(setting?.takeIf { it.isNotEmpty() }, "$packageName/$className").joinToString(SEPARATOR)
        }

    /**
     * [setting] without the class [className] of [packageName], in either form (design §4.3, the
     * repair); `null` when it does not name that class, and there is nothing to write.
     */
    fun withoutService(
        setting: String?,
        packageName: String,
        className: String,
    ): String? =
        if (contains(setting, packageName, className)) {
            entries(setting).filterNot { names(it, packageName, className) }.joinToString(SEPARATOR)
        } else {
            null
        }

    /**
     * Whether [readBack], read after a write, names the class [className] of [packageName] and still
     * has every entry [before] had, the write's base: a change made meanwhile shows as one missing.
     */
    fun kept(
        before: String?,
        readBack: String?,
        packageName: String,
        className: String,
    ): Boolean {
        val now = entries(readBack)
        return contains(readBack, packageName, className) &&
            entries(before).filter { it.isNotEmpty() }.all { it in now }
    }

    private fun entries(setting: String?): List<String> = setting.orEmpty().split(SEPARATOR)

    private fun names(
        entry: String,
        packageName: String,
        className: String,
    ): Boolean {
        val slash = entry.indexOf('/')
        if (slash <= 0) return false
        val owner = entry.substring(0, slash)
        val named = entry.substring(slash + 1)
        return owner == packageName && (if (named.startsWith('.')) owner + named else named) == className
    }

    private const val SEPARATOR = ":"
}
