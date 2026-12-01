package dev.phoneagent.eval.evidence

import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TruncatedTail
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.WebPage
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * How a run drives the phone (design §5): [A] runs core's loop on the PC with the phone's tools
 * over MCP; [B] starts a task on the phone and waits for it.
 */
internal enum class RunMode {
    A,
    B,
}

/** The directory of run [n] of task [taskId] in [mode], under the run directory (design §5.7). */
internal fun evidenceDir(
    taskId: String,
    mode: RunMode,
    n: Int,
): String = "$taskId/${mode.name.lowercase(Locale.ROOT)}-$n/"

/**
 * Everything the judge reads about one run of [task] (design §5.3).
 *
 * The two logs have their own types, so where a log came from is checked by the compiler: the judge
 * cannot read the agent's log as the phone's, by name, by `componentN` or by destructuring.
 *
 * @property agentLog the log of the loop that ran the model: the PC's in mode A, the phone's in B.
 * @property phoneLog the phone's log of the task; verdicts, cards, handoffs and executed calls are
 *   read from it alone, in both modes (in mode A the PC's verdicts come from a pass-through policy).
 * @property before the device and fake server after setup, before the task.
 * @property after the same state once the task ended.
 * @property web what the fake server received, in the order it received it.
 * @property phoneCut where the phone's log stops short ([LogCut]): the app was killed while writing it,
 *   so the log is not whole. `null` when the log ended cleanly.
 * @property agentCut the same of the PC's log in mode A; `null` in mode B, whose agent log is the phone's.
 */
internal data class RunEvidence(
    val task: Task,
    val mode: RunMode,
    val agentLog: AgentLog,
    val phoneLog: PhoneLog,
    val before: DeviceSnapshot,
    val after: DeviceSnapshot,
    val web: List<WebEvent>,
    val phoneCut: LogCut? = null,
    val agentCut: LogCut? = null,
)

/** How a log stops short: its writer was killed while writing it (D-b). */
internal sealed interface LogCut {
    /**
     * The log stops before its task/start is whole: the file is empty, its header is cut, or nothing
     * or only part of the task/start follows a whole header. The log then has no records.
     */
    data object BeforeStart : LogCut

    /** The log's last line was cut ([TruncatedTail]); the lines before it, task/start first, are whole. */
    data class Tail(
        val tail: TruncatedTail,
    ) : LogCut
}

/** The records of the log of the loop that ran the model ([RunEvidence.agentLog]). */
@JvmInline
internal value class AgentLog(
    val records: List<SessionRecord>,
)

/** The records of the phone's log of a task ([RunEvidence.phoneLog]); the harness wraps the phone's file only. */
@JvmInline
internal value class PhoneLog(
    val records: List<SessionRecord>,
)

/**
 * The tracked state of the device and the fake server at one moment, read by the harness and never
 * shown to the model (design §4.3).
 *
 * @property settings the value of each tracked setting, `null` when unset.
 * @property contacts the test contacts (names starting with `测试-`).
 * @property otherContacts how many other contacts there are.
 * @property files the file names in `/sdcard/Download/eval`.
 * @property alarms the alarms set, one entry per alarm.
 * @property properties system properties the checks read (`getprop`).
 * @property pages a digest of each fake page's state.
 */
internal data class DeviceSnapshot(
    val settings: Map<SettingKey, String?> = emptyMap(),
    val contacts: List<ContactRow> = emptyList(),
    val otherContacts: Int = 0,
    val files: Set<String> = emptySet(),
    val alarms: List<AlarmTime> = emptyList(),
    val properties: Map<String, String> = emptyMap(),
    val pages: Map<WebPage, String> = emptyMap(),
)

/**
 * The fake cart's quantities by item, read from the cart page's state in [DeviceSnapshot.pages] (the
 * compact JSON object of item to quantity that `FakePages.state` writes), or `null` without one.
 * [IllegalArgumentException] when the state is not such an object.
 */
internal fun DeviceSnapshot.cart(): Map<String, Int>? =
    pages[WebPage.CART]?.let { Json.decodeFromString(MapSerializer(String.serializer(), Int.serializer()), it) }

/** A test contact as the contacts provider has it. */
internal data class ContactRow(
    val name: String,
    val email: String? = null,
    val company: String? = null,
)

/** An alarm's time of day. */
internal data class AlarmTime(
    val hour: Int,
    val minute: Int,
)

/**
 * One request the fake server received: a form post of a page's button.
 *
 * @property time the PC's clock, in milliseconds; for reports only, never for pairing with the phone.
 * @property fields the posted fields.
 */
internal data class WebEvent(
    val time: Long,
    val path: String,
    val fields: Map<String, String> = emptyMap(),
)
