package dev.phoneagent.app.task

import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * A computer's task, shown in the chat: its log and its cards. Only the server runs it, so it is
 * never resumed from the phone: a command on the phone ends it and opens a task of the phone's own.
 * It runs on the main display, so it holds nothing to give back and has no display to lose.
 */
internal class ComputerSession(
    private val setup: AgentSetup,
) : TaskSession {
    override suspend fun resume(scope: CoroutineScope): TaskRuntime =
        error("a computer's task is resumed only by its server")

    override suspend fun log(): SessionLog = SessionStore.read(setup.files)

    override val cards: StepCards = StepCards.of(setup.registry)

    override val plan: SurfacePlan = SurfacePlan.Main(reason = null)

    /** Closes the task's screen port (its reads made off the call, `AndroidScreen.close`); nothing else is held. */
    override suspend fun close() {
        (setup.screen as? AutoCloseable)?.close()
    }

    override val lost: Flow<Unit> = emptyFlow()
}
