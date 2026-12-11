package dev.phoneagent.app.helper

import android.content.Intent
import android.view.Surface
import dev.phoneagent.privileged.DisplayResult
import dev.phoneagent.privileged.ProbeKeys
import dev.phoneagent.privileged.StartResult
import java.util.IdentityHashMap

/**
 * A helper without a device: displays, tasks on them and mutes are a small model the test can
 * read and change. Every call is recorded in [calls]; [fail] makes the next calls throw
 * [HelperCallException] (a helper that died), [onCall] runs before each one.
 */
internal class FakeHelperCore(
    override val pid: Int = 4242,
) : HelperCore {
    /** This fake itself: another one is another connection, also with the same [pid]. */
    override val connection: Any get() = this

    val calls = ArrayList<String>()
    var fail: String? = null
    var onCall: (String) -> Unit = {}

    var probeReport = ProbeReport(true, listOf(ProbeKeys.Step.DISPLAY to ProbeKeys.RESULT_OK))
    var nextDisplay = 11
    var createAnswer: Int? = null
    val displays = LinkedHashMap<Int, Triple<Int, Int, Int>>()
    val released = ArrayList<Int>()

    /** Task id on top of each display. */
    val top = HashMap<Int, Int>()

    /** Per task id, its packages as [taskOnTop] answers them; none by default. */
    val packagesOf = HashMap<Int, List<String>>()

    /** Per display, the packages of its other tasks as [taskOnTop] answers them; none by default. */
    val othersOn = HashMap<Int, Set<String>>()

    /** Displays [taskOnTop] answers [TopTask.Unknown] for, as when the task list cannot be read. */
    val unknownTop = HashSet<Int>()

    /**
     * Displays with a task whose activities the system did not report: [taskOnTop] answers them
     * with [TopTask.On.complete] false.
     */
    val incompleteOn = HashSet<Int>()

    /** The display each task moved by the default [move] is on now. */
    val on = HashMap<Int, Int>()

    /** What [moveTask] answers; by default it moves the task and answers true. */
    var move: (taskId: Int, displayId: Int) -> Boolean = { taskId, displayId ->
        top.entries.removeIf { it.value == taskId }
        top[displayId] = taskId
        on[taskId] = displayId
        true
    }

    /** Window lengths `watchMainScreen` was asked for, in order. */
    val watches = ArrayList<Int>()

    /**
     * What `mainArrivals` knows: each one is answered to a call from at or before its time, with the
     * display its task is on now ([on]) as its `now`, as the helper reads it at each call.
     */
    val arrivals = ArrayList<MainArrival>()

    /**
     * The number the helper gave each entry of [arrivals] (by identity, as it first answered it, in
     * the list's order): an entry answered again keeps it; a copy is another arrival.
     */
    private val numbers = IdentityHashMap<MainArrival, Long>()
    var startAnswer = StartResult.OK
    val started = ArrayList<Triple<Int, Intent, Boolean>>()
    val strokes = ArrayList<Triple<IntArray, IntArray, LongArray>>()
    var strokeAnswer = true
    val keys = ArrayList<Pair<Int, Int>>()
    val muted = LinkedHashMap<String, Boolean>()

    /** What [setAudioMuted] answers; any answer but [MuteAnswer.DONE] leaves the package's sound as it was. */
    var muteAnswer: (packageName: String, muted: Boolean) -> MuteAnswer = { _, _ -> MuteAnswer.DONE }

    private fun record(call: String) {
        calls += call
        onCall(call)
        fail?.let { throw HelperCallException("$call: $it", IllegalStateException(it)) }
    }

    override fun probe(): ProbeReport {
        record("probe")
        return probeReport
    }

    override fun createDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
    ): Int {
        record("createDisplay ${width}x$height@$dpi")
        createAnswer?.let { return it }
        val id = nextDisplay++
        displays[id] = Triple(width, height, dpi)
        return id
    }

    override fun releaseDisplay(displayId: Int) {
        record("releaseDisplay $displayId")
        displays.remove(displayId)
        released += displayId
    }

    override fun startActivity(
        displayId: Int,
        intent: Intent,
        cold: Boolean,
    ): Int {
        record("startActivity $displayId")
        started += Triple(displayId, intent, cold)
        return startAnswer
    }

    override fun topTask(displayId: Int): Int {
        record("topTask $displayId")
        return top[displayId] ?: -1
    }

    /**
     * The task on top as [top] says, with [packagesOf] it and [othersOn] the display, complete
     * unless the display is in [incompleteOn].
     */
    override fun taskOnTop(displayId: Int): TopTask {
        record("taskOnTop $displayId")
        val taskId = top[displayId]
        val complete = displayId !in incompleteOn
        return when {
            displayId in unknownTop -> TopTask.Unknown
            taskId == null -> TopTask.Empty
            else -> TopTask.On(taskId, packagesOf[taskId].orEmpty(), othersOn[displayId].orEmpty(), complete)
        }
    }

    override fun moveTask(
        taskId: Int,
        displayId: Int,
    ): Boolean {
        record("moveTask $taskId $displayId")
        return move(taskId, displayId)
    }

    /** Watches the main display (display 0): its top task, -1 when there is none. */
    override fun watchMainScreen(windowMs: Int): Int {
        record("watchMainScreen $windowMs")
        watches += windowMs
        return top[MAIN_DISPLAY] ?: -1
    }

    override fun mainArrivals(sinceUptimeMs: Long): MainArrivals {
        record("mainArrivals $sinceUptimeMs")
        arrivals.forEach { numbers.getOrPut(it) { numbers.size.toLong() } }
        val since = arrivals.filter { it.at >= sinceUptimeMs }
        return MainArrivals(
            since.map { arrival ->
                arrival.copy(now = on[arrival.taskId] ?: arrival.now, seq = numbers.getValue(arrival))
            },
            true,
        )
    }

    override fun injectStroke(
        displayId: Int,
        xs: IntArray,
        ys: IntArray,
        times: LongArray,
    ): Boolean {
        record("injectStroke $displayId")
        strokes += Triple(xs, ys, times)
        return strokeAnswer
    }

    override fun injectKey(
        displayId: Int,
        keyCode: Int,
    ): Boolean {
        record("injectKey $displayId $keyCode")
        keys += displayId to keyCode
        return true
    }

    override fun setAudioMuted(
        packageName: String,
        muted: Boolean,
    ): MuteAnswer {
        record("setAudioMuted $packageName $muted")
        val answer = muteAnswer(packageName, muted)
        if (answer == MuteAnswer.DONE) this.muted[packageName] = muted
        return answer
    }

    companion object {
        /** A display id the fake refuses with. */
        const val REFUSED = DisplayResult.REFUSED

        /** The main display's id. */
        const val MAIN_DISPLAY = 0
    }
}
