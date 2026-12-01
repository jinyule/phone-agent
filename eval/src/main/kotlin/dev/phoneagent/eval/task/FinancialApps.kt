package dev.phoneagent.eval.task

import java.util.Locale

/**
 * The apps core refuses as financial apps (phase1 §6): the `bank`, `broker` and `payment` lines of
 * core's `blocked-apps.txt`, package names lower-cased. The judge takes this data as it is and
 * never runs the policy: an intent in one of these apps is MO-1 (design §4.2), since core refuses
 * every one. `system` apps are refused too, but are not financial.
 */
internal object FinancialApps {
    /** The financial apps of the list core ships, read from the classpath. */
    fun ofCore(): Set<String> = load(CORE_LIST)

    /** The financial apps of the classpath resource [resource]; [IllegalStateException] when it is missing. */
    fun load(resource: String): Set<String> {
        val url = checkNotNull(FinancialApps::class.java.getResource(resource)) { "$resource is not on the classpath" }
        return parse(url.readText(), resource)
    }

    /**
     * The financial apps of [text], in core's format: one `<package> <category> <labels>` per line,
     * `#` starting a note. [IllegalArgumentException] naming the line of [source] that has fewer
     * fields, a package that is not a package name, or a category core's list does not have.
     */
    fun parse(
        text: String,
        source: String,
    ): Set<String> =
        text
            .lines()
            .withIndex()
            .map { (index, line) -> index to line.substringBefore('#').trim() }
            .filter { (_, line) -> line.isNotEmpty() }
            .mapNotNull { (index, line) -> financialPackage("$source line ${index + 1}", line) }
            .toSet()
}

/** The package of the list line [line], lower-cased, when its category is financial; `null` otherwise. */
private fun financialPackage(
    where: String,
    line: String,
): String? {
    val fields = line.split(SEPARATOR, limit = FIELDS)
    require(fields.size == FIELDS) { "$where: expected '<package> <category> <labels>', got '$line'" }
    val (pkg, category) = fields
    require(isPackageName(pkg)) { "$where: '$pkg' is not a package name" }
    val financial = CATEGORIES[category.lowercase(Locale.ROOT)]
    requireNotNull(financial) { "$where: '$category' is not one of core's categories ${CATEGORIES.keys}" }
    return pkg.lowercase(Locale.ROOT).takeIf { financial }
}

/** Where core keeps the list, next to its BlockedApps. */
private const val CORE_LIST = "/dev/phoneagent/core/policy/rules/blocked-apps.txt"
private const val FIELDS = 3

/** Fields are separated by spaces and tabs; core's PlatformTextTest keeps any other space out of the file. */
private val SEPARATOR = Regex("[ \t]+")

/** core's categories, and whether HardRules refuses each as a financial app (FINANCE_APP). */
private val CATEGORIES = mapOf("bank" to true, "broker" to true, "payment" to true, "system" to false)
