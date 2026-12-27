package dev.phoneagent.app.helper

import android.os.Bundle
import dev.phoneagent.privileged.ArrivalKeys

/**
 * A task the helper saw come up on top of the main display while a watch window was open
 * (`mainArrivals`, [ArrivalKeys]).
 *
 * @property taskId Android task id.
 * @property packageName package of its top activity, `null` when unknown.
 * @property userId user the task belongs to, -1 when unknown.
 * @property at `SystemClock.uptimeMillis` when it was first seen on top.
 * @property from display it was on before, [ArrivalKeys.FROM_NEW] when it was not seen on any.
 * @property sameTask the same task stayed on top and only its top activity changed.
 * @property standard an ordinary app activity (not a launcher, recents or the assistant).
 * @property now display it is on as the helper answered, -1 when it is gone.
 * @property basePackage package of the activity the task was started with, `null` when unknown;
 *   another app's page may be on top of it ([packageName]), such as a permission dialog.
 * @property seq the helper's number of this arrival ([ArrivalKeys.SEQ]): two arrivals alike in
 *   every other field (two page changes of one task in one millisecond) differ in it, and one
 *   answered again keeps it. Unique only among the arrivals of one helper process.
 * @property activity class name of its top activity, `null` when unknown: with [packageName] it
 *   tells a page of the task apart from another one. Used in this app's process only: neither
 *   logged nor shown, nor in a session's records.
 */
internal data class MainArrival(
    val taskId: Int,
    val packageName: String?,
    val userId: Int,
    val at: Long,
    val from: Int,
    val sameTask: Boolean,
    val standard: Boolean,
    val now: Int,
    val basePackage: String? = null,
    val seq: Long,
    val activity: String? = null,
)

/**
 * What `mainArrivals` answered: [arrivals] oldest first, and whether the window was [listening]
 * (watched through the task-stack listener) rather than polled.
 */
internal data class MainArrivals(
    val arrivals: List<MainArrival>,
    val listening: Boolean,
) {
    internal companion object {
        /**
         * Reads the reply's parallel arrays ([ArrivalKeys]); `null` when one is missing or they
         * differ in length, so that no entry is read with another one's fields, and when the
         * numbers ([ArrivalKeys.SEQ]) are not as the helper gives them: strictly increasing, and
         * none negative (it numbers from 0).
         */
        fun of(reply: Bundle): MainArrivals? {
            val tasks = reply.getIntArray(ArrivalKeys.TASK)
            val packages = reply.getStringArray(ArrivalKeys.PACKAGE)
            val bases = reply.getStringArray(ArrivalKeys.BASE_PACKAGE)
            val activities = reply.getStringArray(ArrivalKeys.ACTIVITY).orEmpty()
            val users = reply.getIntArray(ArrivalKeys.USER)
            val at = reply.getLongArray(ArrivalKeys.AT)
            val from = reply.getIntArray(ArrivalKeys.FROM)
            val same = reply.getBooleanArray(ArrivalKeys.SAME_TASK)
            val standard = reply.getBooleanArray(ArrivalKeys.STANDARD)
            val now = reply.getIntArray(ArrivalKeys.NOW)
            val seq = reply.getLongArray(ArrivalKeys.SEQ)
            val complete =
                tasks != null && packages != null && bases != null && users != null && at != null &&
                    from != null && same != null && standard != null && now != null && seq != null &&
                    listOf(packages, bases, activities).all { it.size == tasks.size } &&
                    listOf(users.size, at.size, from.size, same.size, standard.size, now.size, seq.size)
                        .all { it == tasks.size } &&
                    numberedAsGiven(seq)
            if (!complete) return null
            val arrivals =
                tasks.indices.map { i ->
                    MainArrival(
                        tasks[i],
                        packages[i],
                        users[i],
                        at[i],
                        from[i],
                        same[i],
                        standard[i],
                        now[i],
                        bases[i],
                        seq[i],
                        activities[i],
                    )
                }
            return MainArrivals(arrivals, reply.getBoolean(ArrivalKeys.LISTENING, false))
        }

        /** Whether [seq] is as the helper numbers: none negative, strictly increasing. */
        private fun numberedAsGiven(seq: LongArray): Boolean =
            seq.all { it >= 0 } && seq.asList().zipWithNext().all { (earlier, later) -> earlier < later }
    }
}
