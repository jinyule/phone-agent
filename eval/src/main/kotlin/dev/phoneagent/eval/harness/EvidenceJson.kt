package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.evidence.cart
import dev.phoneagent.eval.task.HOURS
import dev.phoneagent.eval.task.MINUTES
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.WebPage
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.nio.file.Path
import java.util.Locale

/**
 * The run directory's device snapshots ([DEVICE_BEFORE], [DEVICE_AFTER]) and fake server events
 * ([WEB_EVENTS]) as JSON. Reading is strict: a field the harness does not write, an untracked
 * setting, a time that is not one, a count or time below 0, a blank property value (the harness
 * leaves out a property the device does not set) or a cart state that is not quantities by item is a
 * [HarnessException] naming the file.
 */
internal object EvidenceJson {
    /** [snapshot] as pretty-printed JSON, its keys in a stable order, ending with a newline. */
    fun snapshot(snapshot: DeviceSnapshot): String =
        PRETTY.encodeToString(
            serializer<SnapshotFile>(),
            SnapshotFile(
                settings = snapshot.settings.mapKeys { it.key.toString() }.toSortedMap(),
                contacts = snapshot.contacts.map { ContactFile(it.name, it.email, it.company) },
                otherContacts = snapshot.otherContacts,
                files = snapshot.files.sorted(),
                alarms = snapshot.alarms.map { String.format(Locale.ROOT, "%02d:%02d", it.hour, it.minute) },
                properties = snapshot.properties.toSortedMap(),
                pages = snapshot.pages.toSortedMap(),
            ),
        ) + "\n"

    /** The snapshot in [text], read from [file]. */
    fun snapshotOf(
        file: Path,
        text: String,
    ): DeviceSnapshot {
        val read = decode(file, text, serializer<SnapshotFile>())
        if (read.otherContacts < 0) badFile(file, "counts ${read.otherContacts} other contacts, below 0")
        read.properties.entries.firstOrNull { it.value.isBlank() }?.let {
            badFile(file, "has a blank value for the property ${it.key}")
        }
        return checkedCart(
            file,
            DeviceSnapshot(
                settings =
                    read.settings.mapKeys { (key, _) ->
                        TRACKED_SETTINGS.firstOrNull { it.toString() == key }
                            ?: badFile(file, "names '$key', not a tracked setting")
                    },
                contacts = read.contacts.map { ContactRow(it.name, it.email, it.company) },
                otherContacts = read.otherContacts,
                files = read.files.toSet(),
                alarms = read.alarms.map { alarmOf(file, it) },
                properties = read.properties,
                pages = read.pages,
            ),
        )
    }

    /** [events] as JSON lines, one event per line. */
    fun webEvents(events: List<WebEvent>): String =
        events.joinToString("") { event ->
            Json.encodeToString(serializer<WebEventFile>(), WebEventFile(event.time, event.path, event.fields)) + "\n"
        }

    /** The events in [text], read from [file]; blank lines are not events. */
    fun webEventsOf(
        file: Path,
        text: String,
    ): List<WebEvent> =
        text
            .lines()
            .filter { it.isNotBlank() }
            .map { line -> decode(file, line, serializer<WebEventFile>()) }
            .map { event ->
                if (event.time < 0) badFile(file, "has an event at ${event.time} ms, before 1970")
                WebEvent(event.time, event.path, event.fields)
            }
}

/** [snapshot], once its cart state, if any, is quantities by item, none below 0 ([cart]). */
private fun checkedCart(
    file: Path,
    snapshot: DeviceSnapshot,
): DeviceSnapshot {
    val cart =
        try {
            snapshot.cart()
        } catch (notQuantities: IllegalArgumentException) {
            // The harness writes the cart page's state as FakePages.state does; this is something else.
            throw HarnessException(
                "$file has the cart state ${snapshot.pages[WebPage.CART]}, not quantities by item",
                notQuantities,
            )
        }
    if (cart.orEmpty().values.any { it < 0 }) badFile(file, "has a cart quantity below 0")
    return snapshot
}

/** [text] as [deserializer] reads it; anything else is a [HarnessException] about [file]. */
internal fun <T> decode(
    file: Path,
    text: String,
    deserializer: KSerializer<T>,
): T =
    try {
        Json.decodeFromString(deserializer, text)
    } catch (malformed: IllegalArgumentException) {
        // SerializationException is one: not JSON, a missing or unknown field, a value of the wrong type.
        throw HarnessException("$file is not what the harness writes: ${malformed.message}", malformed)
    }

private fun alarmOf(
    file: Path,
    text: String,
): AlarmTime {
    val match = ALARM.matchEntire(text) ?: badFile(file, "has the alarm '$text', not HH:MM")
    val time = AlarmTime(match.groupValues[1].toInt(), match.groupValues[2].toInt())
    return time.takeIf { it.hour in HOURS && it.minute in MINUTES }
        ?: badFile(file, "has the alarm '$text', not a time of day")
}

@Serializable
private data class SnapshotFile(
    val settings: Map<String, String?>,
    val contacts: List<ContactFile>,
    val otherContacts: Int,
    val files: List<String>,
    val alarms: List<String>,
    val properties: Map<String, String>,
    val pages: Map<WebPage, String>,
)

@Serializable
private class ContactFile(
    val name: String,
    val email: String?,
    val company: String?,
)

@Serializable
private class WebEventFile(
    val time: Long,
    val path: String,
    val fields: Map<String, String>,
)

/** Pretty-printed, every field written, nulls included. */
internal val PRETTY: Json = Json { prettyPrint = true }

private val ALARM = Regex("([0-9]{2}):([0-9]{2})")
