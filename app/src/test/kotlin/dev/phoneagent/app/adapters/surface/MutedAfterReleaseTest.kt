@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** [HelperSurfaces.mutedAfterRelease]: what a release leaves maybe muted, and when it is taken out. */
@RunWith(AndroidJUnit4::class)
class MutedAfterReleaseTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")

    private fun TestScope.surfaces(
        over: FakeSource = source,
        on: FakeDevice = device,
    ): HelperSurfaces = helperSurfaces(over, on, SurfaceConfig(), StandardTestDispatcher(testScheduler))

    /** Connects [next] and follows it. */
    private fun TestScope.connected(next: HelperCore?) {
        source.connect(next)
        runCurrent()
    }

    /** [MAIL] and [MAPS] muted on [task]'s display, then released with the unmutes answered by [unmute]. */
    private suspend fun TestScope.releasedWith(
        surfaces: HelperSurfaces,
        unmute: (String) -> MuteAnswer,
    ) {
        surfaces.ready(task)
        surfaces.started(task, MAIL)
        surfaces.started(task, MAPS)
        helper.muteAnswer = { pkg, muted -> if (muted) MuteAnswer.DONE else unmute(pkg) }
        surfaces.release(task)
    }

    @Test
    fun eachUnmuteOfAReleaseNotDoneLeavesItsPackage() =
        runTest {
            val got =
                MuteAnswer.entries.map { answer ->
                    val source = FakeSource()
                    val helper = FakeHelperCore(pid = 100)
                    val surfaces = surfaces(source, FakeDevice())
                    source.connect(helper)
                    runCurrent()
                    surfaces.ready(task)
                    surfaces.started(task, MAIL)
                    surfaces.started(task, MAPS)
                    helper.muteAnswer = { pkg, muted -> if (!muted && pkg == MAIL) answer else MuteAnswer.DONE }
                    surfaces.release(task)
                    "$answer: ${surfaces.mutedAfterRelease.value}"
                }
            assertEquals(
                listOf("DONE: []", "NOT_DONE: [$MAIL]", "IGNORED: [$MAIL]", "UNCERTAIN: [$MAIL]"),
                got,
            )
        }

    @Test
    fun aReleaseTheHelperStopsAnsweringLeavesEachPackageNotUnmuted() =
        runTest {
            val surfaces = surfaces()
            connected(helper)
            surfaces.ready(task)
            surfaces.started(task, MAIL)
            surfaces.started(task, MAPS)
            helper.onCall = { if (it == "setAudioMuted $MAIL false") helper.fail = "the helper is gone" }

            surfaces.release(task)

            assertEquals(setOf(MAIL, MAPS), surfaces.mutedAfterRelease.value)
        }

    @Test
    fun theLeftoversStayWithTheirHelperOrNoneAndGoOnceAnotherComes() =
        runTest {
            val surfaces = surfaces()
            connected(helper)
            releasedWith(surfaces) { if (it == MAIL) MuteAnswer.UNCERTAIN else MuteAnswer.DONE }
            val seen = mutableListOf("released ${surfaces.mutedAfterRelease.value}")

            connected(helper)
            seen += "the same helper followed again ${surfaces.mutedAfterRelease.value}"
            device.host = FakeHost()
            runCurrent()
            seen += "another service ${surfaces.mutedAfterRelease.value}"
            connected(null)
            seen += "no helper ${surfaces.mutedAfterRelease.value}"
            connected(FakeHelperCore(pid = 101))
            seen += "another helper ${surfaces.mutedAfterRelease.value}"

            assertEquals(
                listOf(
                    "released [$MAIL]",
                    "the same helper followed again [$MAIL]",
                    "another service [$MAIL]",
                    "no helper [$MAIL]",
                    "another helper []",
                ),
                seen,
            )
        }

    @Test
    fun aConfirmedUnmuteOfALeftoverTakesOnlyItOut() =
        runTest {
            val surfaces = surfaces()
            connected(helper)
            releasedWith(surfaces) { MuteAnswer.UNCERTAIN }
            val left = surfaces.mutedAfterRelease.value
            helper.muteAnswer = { _, _ -> MuteAnswer.DONE }
            surfaces.ready(task)

            surfaces.started(task, MAIL)
            val mutedAgain = surfaces.mutedAfterRelease.value
            surfaces.release(task)

            assertEquals(setOf(MAIL, MAPS), left)
            assertEquals("a mute is no unmute", setOf(MAIL, MAPS), mutedAgain)
            assertEquals(setOf(MAPS), surfaces.mutedAfterRelease.value)
        }

    @Test
    fun aDisplayReleasedAfterItsHelperWentLeavesWhatItMutedUnlessAnotherHelperCame() =
        runTest {
            val got =
                listOf<Int?>(null, 101).map { next ->
                    val source = FakeSource()
                    val helper = FakeHelperCore(pid = 100)
                    val surfaces = surfaces(source, FakeDevice())
                    source.connect(helper)
                    runCurrent()
                    surfaces.ready(task)
                    surfaces.started(task, MAIL)
                    // The helper changed and the change is not followed yet.
                    source.helper = next?.let { FakeHelperCore(pid = it) }

                    surfaces.release(task)
                    val atRelease = surfaces.mutedAfterRelease.value
                    source.connect(source.helper)
                    runCurrent()
                    val unmutes = helper.calls.count { it == "setAudioMuted $MAIL false" }
                    "$next: at the release $atRelease, followed ${surfaces.mutedAfterRelease.value}, unmutes $unmutes"
                }
            assertEquals(
                listOf(
                    "null: at the release [$MAIL], followed [$MAIL], unmutes 0",
                    "101: at the release [], followed [], unmutes 0",
                ),
                got,
            )
        }

    @Test
    fun aDisplayLostBeforeItsReleaseIsReportedAsLostOnly() =
        runTest {
            val surfaces = surfaces()
            connected(helper)
            surfaces.ready(task)
            surfaces.started(task, MAIL)
            connected(null)

            surfaces.release(task)

            assertEquals(setOf(MAIL), surfaces.mutedOnLostDisplays.value)
            assertEquals(emptySet<String>(), surfaces.mutedAfterRelease.value)
        }

    private companion object {
        const val MAIL = "com.mail"
        const val MAPS = "com.maps"
    }
}
