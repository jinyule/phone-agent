package dev.phoneagent.app.setup

/**
 * [SecureSettings] in a map, recording each read by name and each write as `name=value`. [refuse] makes every write
 * throw SecurityException, as without the permission; [taken] decides whether a write is kept
 * and reported taken; [afterWrite] runs after each write that was kept, as another writer would.
 */
internal class MapSecureSettings(
    vararg initial: Pair<String, String>,
) : SecureSettings {
    val values: MutableMap<String, String> = mutableMapOf(*initial)
    val reads = mutableListOf<String>()
    val writes = mutableListOf<String>()
    var refuse = false
    var taken: (name: String, value: String) -> Boolean = { _, _ -> true }
    var afterWrite: (name: String) -> Unit = {}

    override fun string(name: String): String? {
        reads += name
        return values[name]
    }

    override fun int(
        name: String,
        default: Int,
    ): Int {
        reads += name
        return values[name]?.toIntOrNull() ?: default
    }

    override fun putString(
        setting: WrittenSetting,
        value: String,
    ): Boolean = put(setting.key, value)

    override fun putInt(
        setting: WrittenSetting,
        value: Int,
    ): Boolean = put(setting.key, "$value")

    private fun put(
        name: String,
        value: String,
    ): Boolean {
        if (refuse) {
            throw SecurityException(
                "Permission denial: writing to secure settings requires WRITE_SECURE_SETTINGS",
            )
        }
        writes += "$name=$value"
        if (!taken(name, value)) return false
        values[name] = value
        afterWrite(name)
        return true
    }
}
