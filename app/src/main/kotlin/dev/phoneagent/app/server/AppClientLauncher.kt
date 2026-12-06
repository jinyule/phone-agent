package dev.phoneagent.app.server

import android.content.Context
import dev.phoneagent.app.task.ComputerSession
import dev.phoneagent.app.task.NewSession
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskDevice
import dev.phoneagent.app.task.TaskSlot
import dev.phoneagent.app.task.productConfig
import dev.phoneagent.app.task.sessionStorage
import dev.phoneagent.core.assembly.ClientAssembly
import dev.phoneagent.core.assembly.assembleClient
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.session.TaskStarted
import java.util.UUID

/**
 * Opens the computer's tasks with the app's parts, as the app's own tasks are opened:
 * - a new session among the app's, `filesDir/sessions/<session id>` ([NewSession]);
 * - the computer's assembly ([assembleClient]) with this app's [productConfig], its loop limits
 *   from [client];
 * - the device's parts ([TaskDevice]) on the main display, built with the assembly's analyzer
 *   and the policy tuning of the config it is assembled from;
 *   never on an agent display, and never asked first: the task opens while the computer's call
 *   waits for it, and may run with no one to answer;
 * - the task at [level], unattended when [unattended] says so as it opens (the settings are read
 *   for each task, so a change applies to the next one).
 *
 * A task opens only once it has taken the phone's task slot from [slot]; until then nothing of it
 * is on disk.
 */
internal class AppClientLauncher(
    private val context: Context,
    private val client: ClientConfig,
    private val slot: TaskSlot,
    private val unattended: () -> Boolean,
    private val level: SecurityLevel = SecurityLevel.STANDARD,
) : ClientLauncher {
    private val config = productConfig(context)

    /** The computer's assembly: what the server lists, and what every task is built from. */
    val assembly: ClientAssembly = assembleClient(config)

    private val storage = sessionStorage(context)

    override suspend fun launch(model: ChatModel): ClientLaunch? {
        val session = NewSession.of(storage)
        val task = TaskId(UUID.randomUUID().toString())
        val device = TaskDevice.of(context, SurfacePlan.Main(reason = null), task, assembly.analyzer, config.tuning)
        val setup =
            assembly.setup(
                model,
                task,
                session.files,
                device.screen,
                device.surfaces,
                device.apps,
                client,
            )
        if (!slot.claimForClient(setup.taskId, ComputerSession(setup))) return null
        return ClientLaunch(setup, session.id, TaskStarted(level, unattended()))
    }
}
