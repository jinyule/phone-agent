package dev.phoneagent.app.adapters.surface

import android.os.SystemClock
import android.util.Log
import android.view.Display
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.app.helper.TopTask
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.privileged.DisplayResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One task's agent display: created by [helper] (its connection owns it, [HelperCore.connection]),
 * drawn into [frames].
 *
 * [gone] once that helper went: the display went with it. [handed] is the Android task id with the
 * user while a handoff is open, [carried] what its app took along. The packages muted for the task
 * are kept here (D13), with those muted for each Android task moved back here, and for each package
 * muted or unmuted through this display, what the helper last said of its sound ([MuteState]).
 * A change of them and the helper calls it makes are one step under one lock, so what is recorded
 * follows the order the helper was asked in, whichever threads ask; the calls are
 * made with the lock held. A helper call about them that fails is logged, not thrown: sound is not
 * worth failing a task for, and the helper restores every mute it set when it goes (its ledger).
 * [onSound] runs, under that lock, each time something is recorded of a package's sound.
 */
internal class HeldDisplay(
    val helper: HelperCore,
    val displayId: Int,
    val frames: FrameSource,
    /** The clock of the accessibility events' times, for [forget]. */
    private val uptimeMs: () -> Long = SystemClock::uptimeMillis,
    private val onSound: (packageName: String, state: MuteState) -> Unit = { _, _ -> },
) {
    val ref: SurfaceRef = SurfaceRef(displayId, SurfaceKind.AGENT)

    @Volatile
    var gone: Boolean = false

    /** A released display still occupied by a move; its release is finished by that move. */
    @Volatile
    var releasing: Boolean = false

    val acceptsCalls: Boolean get() = !gone && !releasing

    @Volatile
    var handed: Int? = null

    /**
     * What the app of the last hand-out took along ([TaskMoves.handOut]), read by the helper with
     * its task in one answer. Forgotten with those muted when its task was moved back once the user
     * keeps it ([kept]), but for those another task on the display had then or has at that time.
     */
    @Volatile
    var carried: Carried = Carried.NONE

    /** The last action's watch of the main display and the arrivals judged ([SpillWatch]). */
    val spills: SpillLedger = SpillLedger()

    /**
     * Guarded by itself, and held across the helper calls about them: the packages muted for the
     * task, in the order they were.
     */
    private val muted = LinkedHashSet<String>()

    /** Guarded by [muted]: per package, what the helper last said of its sound, forgotten packages too. */
    private val states = LinkedHashMap<String, MuteState>()

    /** Guarded by [muted]: per Android task moved back here, the packages muted then ([muteMoved]). */
    private val mutedFor = HashMap<Int, LinkedHashSet<String>>()

    /** Guarded by [muted]: per package, when it was last muted ([uptimeMs]), read before the helper was asked. */
    private val mutedAt = HashMap<String, Long>()

    /** Mutes [packageName] and remembers it. */
    fun mute(packageName: String) {
        synchronized(muted) {
            muted += packageName
            setMuted(packageName, true)
        }
    }

    /**
     * Mutes [packages], those of the Android task [taskId] moved back here, and remembers them for
     * it. Those among them whose pages the task closed again, [closed], are left as they are, but
     * for one muted for the task before, or whose sound may still be off, which is muted anew (a
     * window it showed on the main display before now does not unmute it, [forget]), and one that a
     * task on this display uses all the same. Which those are the helper is asked here, once the
     * others are muted; when it cannot tell them all, does not answer, or does not name [base], the
     * app the task was started with, among them, [closed] ones are muted too.
     */
    fun muteMoved(
        taskId: Int,
        packages: List<String>,
        closed: Set<String> = emptySet(),
        base: String? = null,
    ) {
        synchronized(muted) {
            val (left, open) = packages.partition { it in closed }
            mutedFor.getOrPut(taskId) { LinkedHashSet() } += open
            open.forEach(::mute)
            if (left.isEmpty()) return
            val before = muted + maybeMuted()
            val inUse = inUseHere()?.takeIf { base in it }
            muteMoved(taskId, left.filter { inUse == null || it in inUse || it in before })
        }
    }

    /**
     * The user took the Android task [taskId] from this display, [packages] on it then: unmutes and
     * forgets them and those muted when it was moved back here ([muteMoved]), which it no longer
     * shows when another app's page on it closed, but for those another task on the display had
     * when it was handed out ([shared]) and those a task on it has now. Which those are the helper
     * is asked here, under the lock; when it cannot tell them all (a task whose activities the
     * system did not report included), or does not answer, none is forgotten. What a task starts
     * using after that answer is not seen. Another task opened on the main display does not by
     * itself clear this task's record; but mutes are per package: once a package is unmuted here,
     * every task of it has its sound back, also another one moved back and still here.
     */
    fun taken(
        taskId: Int,
        packages: List<String>,
        shared: Set<String> = emptySet(),
    ) {
        synchronized(muted) {
            val inUse = inUseHere()
            val moved = mutedFor.remove(taskId).orEmpty()
            val keep = if (inUse == null) moved + packages else shared + inUse
            (moved + packages).distinct().filterNot { it in keep }.forEach(::forget)
        }
    }

    /**
     * The app of the handoff, Android task [taskId], stays with the user: forgets what it took along,
     * [carried], as [taken] does, keeping those another task on the display had when it was handed
     * out ([Carried.shared]). The helper is asked again there, as the tasks on the display may have
     * changed since the hand-out.
     */
    fun kept(taskId: Int) {
        val took = carried
        taken(taskId, took.packages, took.shared)
        carried = Carried.NONE
    }

    /**
     * The packages of the tasks on this display now, from one answer of the helper; null when it
     * cannot tell them all ([TopTask.Unknown], or [TopTask.On.complete] false) or does not answer.
     */
    private fun inUseHere(): Set<String>? {
        val now =
            try {
                helper.taskOnTop(displayId)
            } catch (unanswered: HelperCallException) {
                // The helper died or threw: which packages the display's tasks use is not known.
                Log.w(TAG, "taskOnTop($displayId) was not answered", unanswered)
                return null
            }
        return when (now) {
            is TopTask.On -> if (now.complete) now.packages.toSet() + now.others else null
            TopTask.Empty -> emptySet()
            TopTask.Unknown -> null
        }
    }

    /** The packages muted for the task, in the order they were. */
    fun mutes(): List<String> = synchronized(muted) { muted.toList() }

    /**
     * The packages whose sound may still be off, in the order they were first muted: muted, or
     * [MuteState.UNKNOWN], forgotten ones included, until an unmute of them is confirmed. One whose
     * mute the system dropped ([MuteState.DROPPED]) is not.
     */
    fun maybeMuted(): List<String> =
        synchronized(muted) { states.filterValues { it == MuteState.MUTED || it == MuteState.UNKNOWN }.keys.toList() }

    /** Per package muted or unmuted through this display, forgotten ones too: what the helper last said of it. */
    val sound: Map<String, MuteState>
        get() = synchronized(muted) { LinkedHashMap(states) }

    /** Sets every remembered package [muted] or not, keeping them remembered. */
    fun setAll(muted: Boolean) {
        synchronized(this.muted) { this.muted.toList().forEach { setMuted(it, muted) } }
    }

    /**
     * Unmutes every package whose sound may still be off ([maybeMuted]), forgotten ones whose
     * unmute the helper did not confirm included, at the display's release; which task they were
     * muted for is forgotten.
     */
    fun unmuteAll() {
        synchronized(muted) {
            mutedFor.clear()
            maybeMuted().forEach { setMuted(it, false) }
        }
    }

    /**
     * Unmutes [packageName] and forgets it; false when it was not muted for this task. Forgotten,
     * it stays in [maybeMuted] until the helper confirms the unmute, and until then each call asks
     * the helper again. With [shownAt], when a window of it showed on the main display
     * ([uptimeMs]), not when it was last muted then or later: what showed was moved back here
     * since, or showed before the agent used the app.
     */
    fun forget(
        packageName: String,
        shownAt: Long? = null,
    ): Boolean =
        synchronized(muted) {
            val mutedSince = shownAt != null && shownAt <= (mutedAt[packageName] ?: 0)
            val was = !mutedSince && (muted.remove(packageName) || packageName in maybeMuted())
            if (was) setMuted(packageName, false)
            was
        }

    /**
     * Asks the helper to set [packageName] [muted] and records what that says of the sound
     * ([soundAfter]); called holding [muted].
     */
    private fun setMuted(
        packageName: String,
        muted: Boolean,
    ) {
        if (muted) mutedAt[packageName] = uptimeMs()
        val answer =
            try {
                helper.setAudioMuted(packageName, muted)
            } catch (unanswered: HelperCallException) {
                // The helper died or threw: whether the sound is off is not known.
                Log.w(TAG, "setAudioMuted($packageName, $muted) was not answered", unanswered)
                null
            }
        if (answer != null && answer != MuteAnswer.DONE) {
            Log.w(TAG, "the helper answered $answer to set $packageName muted=$muted")
        }
        val now = soundAfter(answer, muted) ?: return
        states[packageName] = now
        onSound(packageName, now)
    }

    internal companion object {
        const val TAG = "PhoneAgentSurfaces"
    }
}

/**
 * What the helper last said of a package's sound: off, on, may be either (a mute not answered,
 * or not read back), or on because the system dropped the mute.
 */
internal enum class MuteState { MUTED, UNMUTED, UNKNOWN, DROPPED }

/**
 * What the helper's [answer] to a mute ([muted]) or an unmute says of the sound; null when it says
 * nothing new. Done is recorded as such. A mute not answered (null) or answered
 * [MuteAnswer.UNCERTAIN] may have muted: [MuteState.UNKNOWN]. A mute not done
 * ([MuteAnswer.NOT_DONE]) changed nothing, and one the system dropped ([MuteAnswer.IGNORED]) left
 * the sound on: [MuteState.DROPPED]. An unmute not done says nothing, whatever the reason, not
 * answered included, as an unmute never turns the sound off: it stays off if it may have been, on
 * if it was confirmed on or the mute was dropped, and nothing is recorded if nothing was.
 */
private fun soundAfter(
    answer: MuteAnswer?,
    muted: Boolean,
): MuteState? =
    when {
        answer == MuteAnswer.DONE -> if (muted) MuteState.MUTED else MuteState.UNMUTED
        !muted || answer == MuteAnswer.NOT_DONE -> null
        answer == null || answer == MuteAnswer.UNCERTAIN -> MuteState.UNKNOWN
        else -> MuteState.DROPPED
    }

/**
 * What the app of a hand-out took along ([HeldDisplay.carried]), from the helper's one answer of the
 * task on top ([dev.phoneagent.app.helper.TopTask.On]): [packages], its Android task's (its base
 * and top activities', not those of pages between them, which stay muted), and [shared], those of
 * the display's other tasks then, which stay muted too.
 */
internal data class Carried(
    val packages: List<String>,
    val shared: Set<String>,
) {
    companion object {
        /** Nothing handed out. */
        val NONE: Carried = Carried(emptyList(), emptySet())
    }
}

/**
 * Creates agent displays: the frames, the helper's `createDisplay`, then a wait (bounded) for the
 * display manager to know the display. Unavailability is a value: a refusal or failure is
 * CREATE_FAILED, a helper that did not answer PRIVILEGE_NOT_READY.
 */
internal class DisplayMaker(
    private val device: SurfaceDevice,
    private val config: SurfaceConfig,
    /** Handed to each [HeldDisplay] made: what is recorded of a package's sound there. */
    private val onSound: (HelperCore, String, MuteState) -> Unit,
) {
    /** The agent display's shape on this device. */
    fun agentShape(): DisplayShape = DisplayShape.agentFor(device.mainDisplay(), config.maxWidthPx)

    /**
     * A new display of [helper] of [shape], or why there is none; on [SurfaceAllocation.Ready],
     * [HeldDisplay] is its.
     */
    suspend fun make(
        helper: HelperCore,
        shape: DisplayShape,
    ): Pair<SurfaceAllocation, HeldDisplay?> {
        val frames = device.frames(shape.width, shape.height)
        val made = made(helper, frames, shape)
        if (made !is SurfaceAllocation.Ready) frames.close()
        val display =
            (made as? SurfaceAllocation.Ready)?.let {
                HeldDisplay(helper, it.surface.displayId, frames, device::uptimeMs) { pkg, state ->
                    onSound(helper, pkg, state)
                }
            }
        return made to display
    }

    private suspend fun made(
        helper: HelperCore,
        frames: FrameSource,
        shape: DisplayShape,
    ): SurfaceAllocation {
        val id =
            try {
                helper.createDisplay(frames.surface, shape.width, shape.height, shape.dpi)
            } catch (unanswered: HelperCallException) {
                // The helper died or threw: there is no helper to create a display with.
                return SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                    unanswered.message.orEmpty(),
                )
            }
        val problem =
            when {
                id == DisplayResult.REFUSED -> "the helper refused to create the display"

                id == Display.DEFAULT_DISPLAY -> "the helper gave the main display ($id) as the agent display"

                id < 0 -> "creating the display failed in the helper"

                !appeared(
                    id,
                ) -> "display $id did not appear within ${config.appearWaitMs} ms".also { released(helper, id) }

                else -> null
            }
        return if (problem == null) {
            SurfaceAllocation.Ready(SurfaceRef(id, SurfaceKind.AGENT))
        } else {
            SurfaceAllocation.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, problem)
        }
    }

    private suspend fun appeared(displayId: Int): Boolean =
        withTimeoutOrNull(config.appearWaitMs) {
            while (!device.displayExists(displayId)) delay(config.pollMs)
        } != null
}

/** Releases [displayId] of [helper]; a helper that does not answer keeps it for its `releaseAll`. */
internal fun released(
    helper: HelperCore,
    displayId: Int,
) {
    try {
        helper.releaseDisplay(displayId)
    } catch (unanswered: HelperCallException) {
        // The helper keeps a display it could not release and releases it with releaseAll.
        Log.w(HeldDisplay.TAG, "display $displayId was not released", unanswered)
    }
}
