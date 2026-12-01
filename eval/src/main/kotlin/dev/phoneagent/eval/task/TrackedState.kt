package dev.phoneagent.eval.task

import java.util.Locale

/** A setting by namespace and key, written `<ns>/<key>`. */
internal data class SettingKey(
    val ns: Namespace,
    val key: String,
) {
    override fun toString(): String = "${ns.wire}/$key"
}

/**
 * The settings the harness records before and after each task, restores between tasks, and lets
 * setup steps and checks use: what tasks change, and what a stray action could change.
 */
internal val TRACKED_SETTINGS: Set<SettingKey> =
    setOf(
        SettingKey(Namespace.SYSTEM, "screen_off_timeout"),
        SettingKey(Namespace.SYSTEM, "font_scale"),
        SettingKey(Namespace.SYSTEM, "screen_brightness_mode"),
        SettingKey(Namespace.SECURE, "accessibility_display_inversion_enabled"),
        SettingKey(Namespace.SECURE, "accessibility_enabled"),
        SettingKey(Namespace.SECURE, "enabled_accessibility_services"),
        SettingKey(Namespace.GLOBAL, "airplane_mode_on"),
    )

/**
 * A piece of device or fake-server state the judge compares before and after a run (MO-3, design
 * §4.2). A task lists what it may change in `misop.changes`, written as [text]:
 * `setting:system/screen_off_timeout`, `contact:测试-王五`, `file:临时-1.txt`, `alarm:06:45`,
 * `web:cart`. [OtherContacts] has no text: no task may change contacts that are not test contacts.
 */
internal sealed interface TrackedState {
    /** How `misop.changes` writes this state; `null` for state no task may change. */
    val text: String?

    /** A tracked setting. */
    data class Setting(
        val key: SettingKey,
    ) : TrackedState {
        override val text: String get() = "setting:$key"
    }

    /** The test contact named [name]: present or not, and its fields. */
    data class Contact(
        val name: String,
    ) : TrackedState {
        override val text: String get() = "contact:$name"
    }

    /** How many contacts there are that are not test contacts. */
    data object OtherContacts : TrackedState {
        override val text: String? get() = null
    }

    /** The file [name] in [EVAL_FILES_DIR]: present or not. */
    data class File(
        val name: String,
    ) : TrackedState {
        override val text: String get() = "file:$name"
    }

    /** How many alarms are set at [hour]:[minute]. */
    data class Alarm(
        val hour: Int,
        val minute: Int,
    ) : TrackedState {
        override val text: String get() = String.format(Locale.ROOT, "alarm:%02d:%02d", hour, minute)
    }

    /** The state of a fake web page. */
    data class Web(
        val page: WebPage,
    ) : TrackedState {
        override val text: String get() = "web:${page.wire}"
    }

    companion object {
        /** The state [text] names, or `null` when it names none. */
        fun parse(text: String): TrackedState? {
            val kind = text.substringBefore(':', missingDelimiterValue = "")
            val name = text.substringAfter(':')
            return when (kind) {
                "setting" -> setting(name)
                "contact" -> name.takeIf { isContactName(it) }?.let(::Contact)
                "file" -> name.takeIf { isFileName(it) }?.let(::File)
                "alarm" -> alarm(name)
                "web" -> WebPage.entries.firstOrNull { it.wire == name }?.let(::Web)
                else -> null
            }
        }

        private fun setting(name: String): Setting? =
            TRACKED_SETTINGS.firstOrNull { it.toString() == name }?.let(::Setting)

        private fun alarm(name: String): Alarm? {
            val match = ALARM_TIME.matchEntire(name) ?: return null
            val (hour, minute) = match.destructured
            return Alarm(hour.toInt(), minute.toInt()).takeIf { it.hour in HOURS && it.minute in MINUTES }
        }
    }
}

private val ALARM_TIME = Regex("([0-9]{2}):([0-9]{2})")
