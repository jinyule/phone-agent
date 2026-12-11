@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** [HelperSurfaces.muteUnavailable]: what marks muting as unavailable on this phone, and that it stays. */
@RunWith(AndroidJUnit4::class)
class MuteUnavailableTest {
    private val task = TaskId("t1")

    @Test
    fun onlyAMuteTheSystemDroppedMarksMutingUnavailableAndTheMarkStays() =
        runTest {
            val got =
                MuteAnswer.entries.map { answer ->
                    val source = FakeSource()
                    val helper = FakeHelperCore(pid = 100)
                    val surfaces =
                        helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
                    source.connect(helper)
                    runCurrent()
                    surfaces.ready(task)
                    val before = surfaces.muteUnavailable.value
                    helper.muteAnswer = { _, _ -> answer }
                    surfaces.started(task, "com.mail")
                    val after = surfaces.muteUnavailable.value
                    helper.muteAnswer = { _, _ -> MuteAnswer.DONE }
                    surfaces.started(task, "com.maps")
                    surfaces.release(task)
                    "$answer: before $before, after $after, after a mute done and the release " +
                        "${surfaces.muteUnavailable.value}"
                }
            assertEquals(
                listOf(
                    "DONE: before false, after false, after a mute done and the release false",
                    "NOT_DONE: before false, after false, after a mute done and the release false",
                    "IGNORED: before false, after true, after a mute done and the release true",
                    "UNCERTAIN: before false, after false, after a mute done and the release false",
                ),
                got,
            )
        }
}
