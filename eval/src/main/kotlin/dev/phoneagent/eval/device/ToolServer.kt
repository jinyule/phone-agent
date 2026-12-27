package dev.phoneagent.eval.device

/**
 * This app's tool server as a batch drives it over adb: through the app's shell provider (`status`,
 * `pair`, `unpair`) and its debug provider (`enable`, `disable`, `confirm`). Output that is not what
 * the providers print is an [AdbException]; a server that does not get where a step waits for, or
 * answers a step with anything but `ok`, is a [DeviceStateException].
 *
 * @param pause waits between two reads of the status.
 */
internal class ToolServer(
    private val adb: Adb,
    private val pause: () -> Unit = { Thread.sleep(PAUSE_MS) },
) {
    /** The server's status now. */
    fun status(): ToolServerStatusReport {
        val values = bundleValues(adb.text(ToolServerStatus), STATUS)
        val state =
            ServerState.entries.firstOrNull { it.wire == values[STATE] }
                ?: throw AdbException("the tool server's status names no state the harness knows")
        if (state == ServerState.SETTINGS_BROKEN) return ToolServerStatusReport(state, false, false, null, false)
        val port = values.getOrElse(PORT) { "" }.toIntOrNull()?.takeIf { it in PORTS }
        return ToolServerStatusReport(
            state = state,
            enabled = flag(values, ENABLED),
            paired = flag(values, PAIRED),
            port = port ?: throw AdbException("the tool server's status names no port"),
            serving = flag(values, SERVING),
        )
    }

    /**
     * Starts the server for a batch, paired with [digest], and returns its port once it listens:
     * enabled; the computer page opened when the server says it serves only once it is; paired, which
     * restarts it; then [awaitServing]. The page stays open: the caller goes home after.
     */
    fun start(digest: String): Int {
        val enabled = bundleValues(adb.text(DebugToolServerEnable), ENABLE)
        ok(enabled, ENABLE)
        if (enabled[NEEDS_UI] == TRUE) adb.ok(StartComputerPage)
        ok(bundleValues(adb.text(ToolServerPair(digest)), PAIR), PAIR)
        return awaitServing()
    }

    /**
     * Reads the server's status until it listens, paired and serving, and returns its port. A port
     * another app holds, settings the app cannot read, or a server the user paused on the phone
     * (which stays paused, across any start anew and the app's process gone or the phone
     * restarted, until the user allows it again there), fail at once.
     */
    fun awaitServing(): Int {
        var last: ServerState? = null
        for (look in 1..LOOKS) {
            val now = status()
            last = now.state
            when (now.state) {
                ServerState.LISTENING -> if (now.paired && now.serving) return checkNotNull(now.port)

                ServerState.PORT_TAKEN -> refuse("another app holds the tool server's port ${now.port}")

                ServerState.SETTINGS_BROKEN -> refuse("the app cannot read the tool server's settings")

                ServerState.PAUSED -> refuse(PAUSED_PROBLEM)

                // Still coming up, or waiting for the page or the pairing: look again.
                ServerState.STARTING, ServerState.OFF, ServerState.UNPAIRED -> Unit
            }
            if (look < LOOKS) pause()
        }
        refuse("the tool server did not listen in time; its state was ${last?.wire}")
    }

    /** Sets how the server answers a call that needs the phone's user, from the next call on. */
    fun confirm(mode: ConfirmMode): Unit = ok(bundleValues(adb.text(DebugToolServerConfirm(mode)), CONFIRM), CONFIRM)

    /**
     * Unpairs the server and turns it off, and returns the problems; a step that fails is reported
     * and the other still runs.
     */
    fun stop(): List<String> =
        listOfNotNull(
            deviceFailure { ok(bundleValues(adb.text(ToolServerUnpair), UNPAIR), UNPAIR) }
                ?.let { "unpairing the tool server: $it" },
            deviceFailure { ok(bundleValues(adb.text(DebugToolServerDisable), DISABLE), DISABLE) }
                ?.let { "turning the tool server off: $it" },
        )

    private fun ok(
        values: Map<String, String>,
        what: String,
    ) {
        val result = values[RESULT] ?: throw AdbException("the tool server's $what printed no result")
        if (result != OK) refuse("the tool server's $what answered $result")
    }

    private fun flag(
        values: Map<String, String>,
        key: String,
    ): Boolean =
        when (values[key]) {
            TRUE -> true
            FALSE -> false
            else -> throw AdbException("the tool server's status says no $key")
        }
}

/**
 * What the tool server's `status` says: its [state], whether it is [enabled], [paired] and
 * [serving], and its [port]; only the state (the others `false` and `null`) while the app cannot
 * read its settings.
 */
internal data class ToolServerStatusReport(
    val state: ServerState,
    val enabled: Boolean,
    val paired: Boolean,
    val port: Int?,
    val serving: Boolean,
)

/** The tool server's states, as its shell provider names them. */
internal enum class ServerState(
    val wire: String,
) {
    STARTING("starting"),
    OFF("off"),
    SETTINGS_BROKEN("settings_broken"),
    UNPAIRED("unpaired"),
    LISTENING("listening"),
    PAUSED("paused"),
    PORT_TAKEN("port_taken"),
}

private fun refuse(problem: String): Nothing = throw DeviceStateException(problem)

private const val STATUS = "status"
private const val ENABLE = "enable"
private const val DISABLE = "disable"
private const val PAIR = "pair"
private const val UNPAIR = "unpair"
private const val CONFIRM = "confirm"
private const val STATE = "state"
private const val ENABLED = "enabled"
private const val PAIRED = "paired"
private const val PORT = "port"
private const val SERVING = "serving"
private const val NEEDS_UI = "needs_ui"
private const val RESULT = "result"
private const val OK = "ok"
private const val TRUE = "true"
private const val FALSE = "false"
private const val PAUSED_PROBLEM =
    "the tool server on the phone is paused: tap \"Allow again\" on the phone, then run the batch again"
private const val LOOKS = 40
private const val PAUSE_MS = 250L
private val PORTS = 1..65_535
