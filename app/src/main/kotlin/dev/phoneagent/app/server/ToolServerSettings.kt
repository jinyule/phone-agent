package dev.phoneagent.app.server

import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.http.ToolServerConfig
import kotlinx.serialization.Serializable

/**
 * The settings of the MCP server, as the computer page edits them. Validated on construction, so a
 * file with a bad value does not load.
 *
 * @property enabled whether the server runs: its service is started from the app while this is on.
 * @property port the port on 127.0.0.1, in [ToolServerConfig.port]'s range.
 * @property confirm what a computer's action that needs confirming gets.
 * @property screenshots whether the computer gets screenshots.
 */
@Serializable
internal data class ToolServerSettings(
    val enabled: Boolean = false,
    val port: Int = ToolServerConfig.DEFAULT_PORT,
    val confirm: Confirm = Confirm.ON_PHONE,
    val screenshots: Boolean = true,
) {
    init {
        server()
    }

    /** The server's configuration: [port], the rest the defaults. */
    fun server(): ToolServerConfig = ToolServerConfig(port = port)

    /** The configuration of the computer's tasks: screenshots by [screenshots], the rest the defaults. */
    fun client(): ClientConfig = ClientConfig(vision = screenshots)

    /** Whether the computer's tasks run unattended: what needs confirming is refused at once. */
    val unattended: Boolean get() = confirm == Confirm.REFUSE
}

/** The port [text] names, when it is one the server listens on; `null` otherwise. */
internal fun serverPort(text: String): Int? {
    val port = text.trim().toIntOrNull() ?: return null
    return try {
        ToolServerConfig(port = port).port
    } catch (ignoredOutOfRange: IllegalArgumentException) {
        // Below 1024 or above 65535: the server refuses it.
        null
    }
}

/** What a computer's action that needs confirming gets. */
@Serializable
internal enum class Confirm {
    /** It waits for the user on the phone, as long as [ClientConfig.waitForUserMs]. */
    ON_PHONE,

    /** It is refused at once. */
    REFUSE,
}
