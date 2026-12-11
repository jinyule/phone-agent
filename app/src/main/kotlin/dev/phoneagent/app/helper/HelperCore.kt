package dev.phoneagent.app.helper

import android.content.Intent
import android.os.Bundle
import android.os.RemoteException
import android.view.Surface
import dev.phoneagent.privileged.IPrivilegedCore
import dev.phoneagent.privileged.MuteResult
import dev.phoneagent.privileged.ProbeKeys
import java.io.IOException

/**
 * The helper calls agent displays use (phase1 §3.5), on one connected helper. [AidlHelperCore]
 * forwards them to `IPrivilegedCore`; JVM tests fake this interface.
 *
 * Every call blocks on Binder: callers run it off the main thread and put no timeout around it (a
 * coroutine timeout cannot interrupt a Binder call, it only leaves the thread behind). A call
 * returns what the helper answered, refusals included (a negative display id, `false` for a stroke
 * it would not inject), or throws [HelperCallException] when the helper is gone or threw.
 */
@Suppress("TooManyFunctions") // One function per IPrivilegedCore capability the app uses.
internal interface HelperCore {
    /** The helper's process. */
    val pid: Int

    /**
     * The helper's connection, compared by identity ([isSameHelper]): every answer of
     * [HelperSource.current] while this helper is connected has the same one, also when it hands
     * off again, and a helper that replaces it has another, also with the same [pid]. Another
     * connection is another helper: displays and tasks of this one are not its.
     */
    val connection: Any

    /** `probe()`: builds a small display of the helper's own, injects one tap there, releases it. */
    fun probe(): ProbeReport

    /** `createDisplay`: the new display id, or a negative `DisplayResult`. */
    fun createDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
    ): Int

    /** `releaseDisplay`; a release that fails waits for `releaseAll` in the helper. */
    fun releaseDisplay(displayId: Int)

    /** `startActivity` for the helper's own user: a `StartResult`. */
    fun startActivity(
        displayId: Int,
        intent: Intent,
        cold: Boolean,
    ): Int

    /** `topTask`: the id of the task on top of [displayId], or -1 when there is none. */
    fun topTask(displayId: Int): Int

    /**
     * `taskOnTop` (protocol 11): the task on top of one of the helper's displays and its packages,
     * with those of the display's other tasks, and whether all of them were read (protocol 12),
     * from one read of the task list; [TopTask.Unknown] for a display not the app's, when the
     * list cannot be read, and when a read cut at its limit has none of the display's tasks
     * (protocol 13). A reply not as the helper gives it ([TopTask.of]), or none, is a call
     * not answered ([HelperCallException]).
     */
    fun taskOnTop(displayId: Int): TopTask

    /** `moveTask`: whether the helper moved the agent's task [taskId] to [displayId]. */
    fun moveTask(
        taskId: Int,
        displayId: Int,
    ): Boolean

    /**
     * `watchMainScreen`: opens (or extends) the helper's watch of the main display for [windowMs]
     * and returns the task on top of it now, -1 when there is none.
     */
    fun watchMainScreen(windowMs: Int): Int

    /**
     * `mainArrivals`: the tasks that came up on top of the main display at or after
     * [sinceUptimeMs] while a watch was open. A reply whose arrays do not line up is not an
     * answer ([HelperCallException]).
     */
    fun mainArrivals(sinceUptimeMs: Long): MainArrivals

    /** `injectStroke`: point `i` is (`xs[i]`, `ys[i]`) at `times[i]` ms after the down. */
    fun injectStroke(
        displayId: Int,
        xs: IntArray,
        ys: IntArray,
        times: LongArray,
    ): Boolean

    /** `injectKey`, allow-listed key codes only. */
    fun injectKey(
        displayId: Int,
        keyCode: Int,
    ): Boolean

    /** `setAudioMuted` for [packageName]: what the helper says it did to the package's sound. */
    fun setAudioMuted(
        packageName: String,
        muted: Boolean,
    ): MuteAnswer
}

/** What the helper says a mute or an unmute did to a package's sound. */
internal enum class MuteAnswer {
    /** Done: the mode the helper wrote is the one it read back (an unmute with nothing to undo too). */
    DONE,

    /** Nothing changed, and the helper knows it: it refused, or its write failed and was read back unchanged. */
    NOT_DONE,

    /**
     * Nothing changed although the write reported success: the system dropped it. This phone does not
     * let the helper mute apps (a vivo phone does so).
     */
    IGNORED,

    /** It may have changed or not: the helper could not read it back, or does not say. */
    UNCERTAIN,
}

/**
 * The connected helper, if any, and its changes. [HelperClient] provides it ([ClientHelperSource]);
 * tests fake it.
 */
internal interface HelperSource {
    /** The helper connected now, or `null` when none is. */
    fun current(): HelperCore?

    /**
     * Calls [listener] after every change of [current], until the returned handle is closed. The
     * listener must not block: it may run inside a handoff.
     */
    fun onChange(listener: () -> Unit): AutoCloseable
}

/** A helper call that did not get an answer: the helper is gone, or it threw. */
internal class HelperCallException(
    message: String,
    cause: Throwable,
) : IOException(message, cause)

/**
 * What `probe()` reported: [ok], and each step that ran, in order, with its result
 * ([ProbeKeys.RESULT_OK] or why that capability does not work here).
 */
internal data class ProbeReport(
    val ok: Boolean,
    val steps: List<Pair<String, String>>,
) {
    /** The steps that did not pass, as `name: reason`. */
    val failures: List<String>
        get() = steps.filter { it.second != ProbeKeys.RESULT_OK }.map { "${it.first}: ${it.second}" }

    internal companion object {
        /**
         * Reads the probe's [Bundle] ([ProbeKeys]). A reply whose step and result arrays are
         * missing or of different lengths is not ok, whatever its [ProbeKeys.OK] says.
         */
        fun of(reply: Bundle): ProbeReport {
            val steps = reply.getStringArray(ProbeKeys.STEPS)
            val results = reply.getStringArray(ProbeKeys.RESULTS)
            return if (steps == null || results == null || steps.size != results.size) {
                ProbeReport(false, listOf(MALFORMED to "the helper's probe reply has no matching steps and results"))
            } else {
                val paired = steps.indices.map { (steps[it] ?: UNNAMED) to (results[it] ?: NO_RESULT) }
                ProbeReport(reply.getBoolean(ProbeKeys.OK, false), paired)
            }
        }

        private const val MALFORMED = "reply"
        private const val UNNAMED = "unnamed step"
        private const val NO_RESULT = "no result"
    }
}

/** Whether [other] is this same helper: the same connection ([HelperCore.connection]); never no helper. */
internal fun HelperCore.isSameHelper(other: HelperCore?): Boolean = other?.connection === connection

/** [HelperSource] over the app's [HelperClient]. */
internal class ClientHelperSource(
    private val client: HelperClient,
) : HelperSource {
    override fun current(): HelperCore? =
        (client.state as? HelperState.Connected)?.let { AidlHelperCore(it.core, it.pid) }

    override fun onChange(listener: () -> Unit): AutoCloseable = client.addListener { listener() }
}

/**
 * [HelperCore] over the helper's Binder. Turns a [RemoteException] (the helper died) and anything
 * the helper threw back over Binder into [HelperCallException], so callers see one failure.
 */
@Suppress("TooManyFunctions") // One override per HelperCore function; each forwards one call.
internal class AidlHelperCore(
    private val core: IPrivilegedCore,
    override val pid: Int,
) : HelperCore {
    /**
     * The helper's Binder, by which [HelperClient] tells a helper that replaces this one from this
     * one handing off again: each handoff gives another interface over it ([IPrivilegedCore.asBinder]).
     */
    override val connection: Any get() = core.asBinder()

    override fun probe(): ProbeReport = ProbeReport.of(call("probe") { core.probe() } ?: Bundle())

    override fun createDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
    ): Int = call("createDisplay") { core.createDisplay(surface, width, height, dpi) }

    override fun releaseDisplay(displayId: Int) = call("releaseDisplay") { core.releaseDisplay(displayId) }

    override fun startActivity(
        displayId: Int,
        intent: Intent,
        cold: Boolean,
    ): Int = call("startActivity") { core.startActivity(displayId, intent, USER_CURRENT, cold) }

    override fun topTask(displayId: Int): Int = call("topTask") { core.topTask(displayId) }

    override fun taskOnTop(displayId: Int): TopTask {
        val reply = call("taskOnTop") { core.taskOnTop(displayId) }
        return reply?.let(TopTask::of)
            ?: throw HelperCallException("taskOnTop: $MALFORMED_TOP", IllegalStateException(MALFORMED_TOP))
    }

    override fun moveTask(
        taskId: Int,
        displayId: Int,
    ): Boolean = call("moveTask") { core.moveTask(taskId, displayId) }

    override fun watchMainScreen(windowMs: Int): Int = call("watchMainScreen") { core.watchMainScreen(windowMs) }

    override fun mainArrivals(sinceUptimeMs: Long): MainArrivals {
        val reply = call("mainArrivals") { core.mainArrivals(sinceUptimeMs) } ?: Bundle()
        return MainArrivals.of(reply)
            ?: throw HelperCallException("mainArrivals: $MALFORMED_ARRIVALS", IllegalStateException(MALFORMED_ARRIVALS))
    }

    override fun injectStroke(
        displayId: Int,
        xs: IntArray,
        ys: IntArray,
        times: LongArray,
    ): Boolean = call("injectStroke") { core.injectStroke(displayId, xs, ys, times) }

    override fun injectKey(
        displayId: Int,
        keyCode: Int,
    ): Boolean = call("injectKey") { core.injectKey(displayId, keyCode) }

    /**
     * The helper's [MuteResult] as the [MuteAnswer] it names; a number this app does not know is
     * [MuteAnswer.UNCERTAIN], the one that assumes nothing.
     */
    override fun setAudioMuted(
        packageName: String,
        muted: Boolean,
    ): MuteAnswer =
        when (call("setAudioMuted") { core.setAudioMuted(packageName, muted) }) {
            MuteResult.DONE -> MuteAnswer.DONE
            MuteResult.NOT_DONE -> MuteAnswer.NOT_DONE
            MuteResult.IGNORED -> MuteAnswer.IGNORED
            else -> MuteAnswer.UNCERTAIN
        }

    private companion object {
        /** `UserHandle.USER_CURRENT`; the helper takes it as its own user. */
        const val USER_CURRENT = -2

        const val MALFORMED_ARRIVALS = "the helper's reply has no arrivals whose arrays line up"

        const val MALFORMED_TOP = "the helper's reply is not a task on top it can give"
    }
}

/**
 * The helper call the setup makes (design §2.3 step 5), apart from [HelperCore], which holds the
 * agent displays' calls. It blocks on Binder, and fails with [HelperCallException] as those do.
 */
internal fun interface SelfGrant {
    /**
     * `grantSelf`: grants this app [permission], which the helper allows for WRITE_SECURE_SETTINGS
     * only; a `GrantResult`.
     */
    fun grantSelf(permission: String): Int
}

/** [SelfGrant] over the helper's Binder. */
internal class AidlSelfGrant(
    private val core: IPrivilegedCore,
) : SelfGrant {
    override fun grantSelf(permission: String): Int = call("grantSelf") { core.grantSelf(permission) }
}

/**
 * Runs the helper call [block] named [what] for [AidlHelperCore] and [AidlSelfGrant]. Binder
 * rethrows what the helper threw as that RuntimeException's own type (SecurityException,
 * IllegalStateException, UnsupportedOperationException for NOT_IMPLEMENTED…): each one is a call
 * the helper did not answer.
 */
@Suppress("TooGenericExceptionCaught")
private inline fun <T> call(
    what: String,
    block: () -> T,
): T =
    try {
        block()
    } catch (gone: RemoteException) {
        throw HelperCallException("$what: the helper is gone", gone)
    } catch (threw: RuntimeException) {
        throw HelperCallException("$what: the helper threw ${threw.javaClass.name}: ${threw.message}", threw)
    }
