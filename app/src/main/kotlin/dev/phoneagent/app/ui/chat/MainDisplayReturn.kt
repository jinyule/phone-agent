package dev.phoneagent.app.ui.chat

import android.view.Display
import dev.phoneagent.app.adapters.screen.IsolatedReads
import dev.phoneagent.app.adapters.screen.ScreenReader
import dev.phoneagent.app.service.AgentAccessibility
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long [MainDisplayReturn] waits for the main display once the app left it, checked as it is
 * built: at most [limitMs] in all; the display counts as settled once the same window of another
 * app has been on top for [quietMs], read every [pollMs].
 */
internal data class ReturnTimings(
    val limitMs: Long = 2_000,
    val quietMs: Long = 300,
    val pollMs: Long = 50,
) {
    init {
        require(limitMs in 1..MAX_LIMIT_MS) { "limitMs must be in 1..$MAX_LIMIT_MS, got $limitMs" }
        require(quietMs in 0..limitMs) { "quietMs must be in 0..limitMs ($limitMs), got $quietMs" }
        require(pollMs in 1..limitMs) { "pollMs must be in 1..limitMs ($limitMs), got $pollMs" }
    }
}

/** The longest [ReturnTimings.limitMs]: the task waits for the answer meanwhile. */
private const val MAX_LIMIT_MS = 10_000L

/** The top-most application window on the main display: its [window] id and the [pkg] of its root. */
internal data class MainFront(
    val window: Int,
    val pkg: String,
)

/**
 * Gives the main display back before an answer that lets a task on it act on the phone again (an
 * approval, a handoff done) goes to the task: the app, which the user opened to answer, moves its
 * task to the back ([leave]), and the answer waits until the main display shows another app's
 * window on top and has settled ([ReturnTimings]), or [ReturnTimings.limitMs] passed. What shows
 * then is the task's again: the policy judges the call on it, as on any screen read after an
 * approval, so this decides nothing of what runs.
 *
 * [front] reads the main display's top-most application window, `null` when it cannot (no
 * accessibility service, its root not readable); blocking calls, made on [io] apart from the
 * wait ([IsolatedReads]): the wait ends at its limit even while a read blocks, a read given up
 * holds the next one until it returns, makes no call after the one it is blocked in, and what it
 * read then is dropped. [ownPackage] is this app's. Once [close]d, reads are made in the caller.
 *
 * It also keeps the one answer that waits for the display ([waitOnce]): the process has one of
 * these for all its waits ([mainDisplayReturnIn]), so every screen of the chat sees the same.
 */
internal class MainDisplayReturn(
    private val ownPackage: String,
    private val timings: ReturnTimings = ReturnTimings(),
    io: CoroutineDispatcher = Dispatchers.IO,
    private val front: suspend () -> MainFront? = ::mainFront,
) : AutoCloseable {
    private val reads = IsolatedReads(io)

    private val waitLock = Any()

    /** The prompt whose answer waits ([waitOnce]) and its wait, until the wait ended. */
    private var waiting: Pair<ShownPrompt, Job>? = null

    /** Whether [close] was called. */
    val closed: Boolean get() = reads.closed

    /**
     * Calls [leave] (moving the app's task to the back; `false` when it did not move) and, when it
     * moved, waits as the class says. Returns whether another app's window settled on top in time.
     */
    suspend fun leave(leave: () -> Boolean): Boolean = leave() && settled()

    /**
     * Starts [wait], the wait of [prompt]'s answer, in [scope], unless the one of [prompt] started
     * here still runs: a chat screen made anew (its activity destroyed and made again) does not
     * give the display back a second time for the card that waits. A wait for another prompt is
     * cancelled first. A wait that ended, however it ended (the card no longer shown included), is
     * forgotten.
     */
    fun waitOnce(
        prompt: ShownPrompt,
        scope: CoroutineScope,
        wait: suspend () -> Unit,
    ) {
        val job =
            synchronized(waitLock) {
                val before = waiting?.takeIf { it.second.isActive }
                if (before?.first == prompt) return
                before?.second?.cancel()
                scope.launch(start = CoroutineStart.LAZY) { wait() }.also { waiting = prompt to it }
            }
        job.invokeOnCompletion { synchronized(waitLock) { if (waiting?.second === job) waiting = null } }
        job.start()
    }

    private suspend fun settled(): Boolean =
        withTimeoutOrNull(timings.limitMs) {
            var last: MainFront? = null
            var quiet = 0L
            while (true) {
                val now = reads.read { front() }
                val other = now != null && now.pkg != ownPackage
                quiet = if (other && now == last) quiet + timings.pollMs else 0
                if (other && quiet >= timings.quietMs) break
                last = now
                delay(timings.pollMs)
            }
            true
        } ?: false

    override fun close() {
        reads.close()
    }
}

/** The one [MainDisplayReturn] whose waits run in a scope, with that scope. */
@Volatile
private var inScope: Pair<CoroutineScope, MainDisplayReturn>? = null

private val inScopeLock = Any()

/**
 * The [MainDisplayReturn] of the waits made in [scope] (the process's, [dev.phoneagent.app.task.Tasks.scopeOf]):
 * one for all of them, closed once [scope] ends.
 */
internal fun mainDisplayReturnIn(
    scope: CoroutineScope,
    ownPackage: String,
): MainDisplayReturn =
    inScope?.takeIf { it.first === scope }?.second
        ?: synchronized(inScopeLock) {
            inScope?.takeIf { it.first === scope }?.second
                ?: MainDisplayReturn(ownPackage).also { returns ->
                    scope.coroutineContext.job.invokeOnCompletion { returns.close() }
                    inScope = scope to returns
                }
        }

/**
 * The main display's top-most application window, from the accessibility service: `null` when its
 * package cannot be read, not a window under it whose package can. Cancelled while the query of
 * the windows blocked, it queries no root once that returns.
 */
private suspend fun mainFront(): MainFront? {
    val host = AgentAccessibility.host.value ?: return null
    val windows = host.windowsOn(Display.DEFAULT_DISPLAY)
    currentCoroutineContext().ensureActive()
    return ScreenReader.topApplication(windows)?.let { (window, pkg) -> MainFront(window.id, pkg) }
}
