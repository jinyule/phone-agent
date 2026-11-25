@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.privileged.DisplayResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The app's SurfaceManager over the helper (WP14 design §1, C2–C16; D11–D13): displays, release,
 * mutes, handoffs. Its capability is in [SurfaceCapabilityTest].
 */
@RunWith(AndroidJUnit4::class)
class HelperSurfacesTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val other = TaskId("t2")

    private fun TestScope.surfaces(
        config: SurfaceConfig = SurfaceConfig(),
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): HelperSurfaces = helperSurfaces(source, device, config, io)

    /** Connects [helper] and runs its probe. */
    private fun TestScope.connected(next: HelperCore = helper) {
        source.connect(next)
        runCurrent()
    }

    /** The [IOException] [block] ends with; it must end with one. */
    private suspend fun failure(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (expected: IOException) {
            return expected
        }
        throw AssertionError("expected an IOException")
    }

    /** The message of the [ScreenUnavailableException] [block] ends with, or `null` when it returns. */
    private suspend fun unavailableBy(block: suspend () -> Unit): String? =
        try {
            block()
            null
        } catch (unavailable: ScreenUnavailableException) {
            unavailable.message
        }

    @Test
    fun severalDisplaysAtOnceAllowConcurrentTasks() =
        runTest {
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()

            assertEquals(SurfaceCapability.Available(concurrentTasks = true), surfaces.capability.value)
        }

    // agentDisplay (C2, C7)

    @Test
    fun aTaskGetsADisplayShapedLikeTheMainOneOnceAndTheSameOneAgain() =
        runTest {
            val surfaces = surfaces()
            connected()
            device.main = DisplayShape(3120, 1440, 560)

            val first = surfaces.agentDisplay(task)
            val again = surfaces.agentDisplay(task)

            assertEquals(SurfaceAllocation.Ready(SurfaceRef(12, SurfaceKind.AGENT)), first)
            assertEquals(first, again)
            assertEquals(1, helper.calls.count { it == "createDisplay 1080x2340@420" })
            assertEquals(SurfaceKind.AGENT, surfaces.displayOf(task)?.ref?.kind)
        }

    @Test
    fun eachTaskHasItsOwnDisplayUpToTheLimit() =
        runTest {
            val two = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()

            val a = two.ready(task)
            val b = two.ready(other)

            assertEquals(listOf(12, 13), listOf(a.displayId, b.displayId))
        }

    @Test
    fun beyondTheLimitASecondTaskGetsNoDisplayRatherThanTheFirstOne() =
        runTest {
            val one = surfaces()
            connected()
            one.ready(task)

            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the limit of 1 agent display(s) at once is reached",
                ),
                one.agentDisplay(other),
            )
        }

    @Test
    fun atTheLimitTheHelperIsNotAskedForAnotherDisplay() =
        runTest {
            val one = surfaces()
            connected()
            one.ready(task)
            val before = helper.calls.toList()

            val refused = one.agentDisplay(other)

            assertEquals(SurfaceUnavailableReason.CREATE_FAILED, (refused as? SurfaceAllocation.Unavailable)?.reason)
            assertEquals("no call to the helper", before, helper.calls)
        }

    @Test
    fun aDisplayThatIsRefusedFailsOrNeverAppearsIsCreateFailedAndCleanedUp() =
        runTest {
            val surfaces = surfaces()
            connected()
            val wrong = ArrayList<String>()
            val cases =
                listOf(
                    DisplayResult.REFUSED to "the helper refused to create the display",
                    DisplayResult.FAILED to "creating the display failed in the helper",
                    null to "display 12 did not appear within 2000 ms",
                )
            for ((answer, why) in cases) {
                helper.createAnswer = answer
                device.exists = { false }
                val made = surfaces.agentDisplay(task)
                val expected = SurfaceAllocation.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, why)
                if (made != expected) wrong += "$why: $made"
                if (!device.queues.last().closed) wrong += "$why: frames left open"
            }

            assertEquals(emptyList<String>(), wrong)
            assertEquals("only the display that was made is released", listOf(11, 12), helper.released)
        }

    @Test
    fun withoutACapabilityTheReasonIsReturnedAndAHelperThatStopsAnsweringIsNotReady() =
        runTest {
            val surfaces = surfaces()
            val none = surfaces.agentDisplay(task)
            connected()
            helper.onCall = { if (it.startsWith("createDisplay")) helper.fail = "the helper is gone" }

            val dying = surfaces.agentDisplay(task)

            assertEquals(
                SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_HELPER),
                none,
            )
            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                    "createDisplay 1080x2340@420: the helper is gone",
                ),
                dying,
            )
        }

    @Test
    fun theHoldersAreTheTasksWithADisplayNotReleasedOrGone() =
        runTest {
            // What the debug self-checks read before they make a display of their own.
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()
            val none = surfaces.holders
            surfaces.ready(task)
            surfaces.ready(other)
            val both = surfaces.holders

            surfaces.release(task)
            val afterRelease = surfaces.holders
            connected(FakeHelperCore(pid = 101))

            assertEquals(emptySet<TaskId>(), none)
            assertEquals(setOf(task, other), both)
            assertEquals(setOf(other), afterRelease)
            assertEquals("a display gone with its helper is held by nobody", emptySet<TaskId>(), surfaces.holders)
        }

    // release (C3) and mutes (D13)

    @Test
    fun releaseFreesTheDisplayItsFramesAndItsMutesOnce() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.maps")
            val mutedBefore = helper.muted.toMap()

            surfaces.release(task)
            surfaces.release(task)

            assertEquals(mapOf("com.mail" to true, "com.maps" to true), mutedBefore)
            assertEquals(mapOf("com.mail" to false, "com.maps" to false), helper.muted)
            assertEquals(listOf(11, display.displayId), helper.released)
            assertTrue(device.queues.last().closed)
            assertNull(surfaces.displayOf(task))
        }

    @Test
    fun anAppShownOnTheMainDisplayIsUnmutedAndForgottenOutsideAHandoff() =
        runTest {
            val surfaces = surfaces()
            connected()
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.maps")

            surfaces.shownOnMain("com.mail")
            surfaces.shownOnMain("com.other")
            surfaces.release(task)

            assertEquals(
                listOf(
                    "setAudioMuted com.mail true",
                    "setAudioMuted com.maps true",
                    "setAudioMuted com.mail false",
                    "setAudioMuted com.maps false",
                ),
                helper.calls.filter { it.startsWith("setAudioMuted") },
            )
        }

    @Test
    fun releaseAlsoUnmutesAForgottenPackageWhoseUnmuteTheHelperRefused() =
        runTest {
            // WP14 r3 N-1: the display is released, not lost, so nothing else reports or retries it.
            val surfaces = surfaces()
            connected()
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.maps")
            var refusals = 1
            helper.muteAnswer = { packageName, muted -> muted || packageName != "com.mail" || refusals-- <= 0 }
            surfaces.shownOnMain("com.mail")
            val mutedBefore = helper.muted.toMap()

            surfaces.release(task)

            assertEquals(mapOf("com.mail" to true, "com.maps" to true), mutedBefore)
            assertEquals(
                listOf(
                    "setAudioMuted com.mail true",
                    "setAudioMuted com.maps true",
                    "setAudioMuted com.mail false",
                    "setAudioMuted com.mail false",
                    "setAudioMuted com.maps false",
                ),
                helper.calls.filter { it.startsWith("setAudioMuted") },
            )
            assertEquals(mapOf("com.mail" to false, "com.maps" to false), helper.muted)
        }

    @Test
    fun duringAHandoffAnAppShownOnTheMainDisplayIsStillMutedAgainOnTheTakeBack() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)

            surfaces.shownOnMain("com.mail")
            surfaces.takeBack(ticket)

            assertEquals(mapOf("com.mail" to true), helper.muted)
        }

    // A helper that goes (C3, mutation 10)

    @Test
    fun aNewHelperTakesTheOldDisplaysAwayAndReleaseOnlyForgetsThem() =
        runTest {
            val surfaces = surfaces()
            val lost = ArrayList<TaskId>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { surfaces.lost.collect { lost += it } }
            connected()
            val old = surfaces.ready(task)
            val next = FakeHelperCore(pid = 101).apply { nextDisplay = 40 }

            connected(next)
            val again = surfaces.agentDisplay(task)
            surfaces.release(task)

            assertEquals(listOf(task), lost)
            assertTrue("the old frames closed", device.queues[1].closed)
            assertEquals(SurfaceAllocation.Ready(SurfaceRef(41, SurfaceKind.AGENT)), again)
            assertEquals("the old helper is not asked to release", listOf(11), helper.released)
            assertEquals(listOf(40, 41), next.released)
            assertEquals(12, old.displayId)
        }

    @Test
    fun theSpillLedgerOfADisplayDoesNotOutliveItsHelper() =
        runTest {
            // WP14 C r3: the ledger keeps the arrivals judged by the helper's numbers, which a new
            // helper starts again from 0. It is part of the display, which goes with its helper.
            val surfaces = surfaces()
            connected()
            surfaces.ready(task)
            val old = checkNotNull(surfaces.displayOf(task))

            connected(FakeHelperCore(pid = 101))

            assertNull("the old helper's display is gone", surfaces.displayOf(task))
            surfaces.ready(task)
            val next = checkNotNull(surfaces.displayOf(task))
            assertEquals(101, next.helper.pid)
            assertNotSame("a new display, with a ledger of its own", old.spills, next.spills)
        }

    @Test
    fun aHelperThatDisconnectsTakesItsDisplaysAndHandoffsWithIt() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)

            source.connect(null)
            runCurrent()

            assertEquals("the helper that made the agent display is gone", unavailableBy { surfaces.takeBack(ticket) })
            assertEquals(
                "the helper that made the agent display is gone",
                unavailableBy { surfaces.handToUser(task, HandoffKind.LOGIN) },
            )
            assertNull(surfaces.displayOf(task))
        }

    @Test
    fun theMutesOfDisplaysLostWithTheirHelperAreKnownUntilAHelperStartsAgain() =
        runTest {
            // WP14 r1 B-S6: a helper that is gone may leave its mutes set until a helper starts again.
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.music")
            surfaces.shownOnMain("com.music")
            surfaces.ready(other)
            surfaces.started(other, "com.video")
            surfaces.release(other)
            val got = mutableListOf(surfaces.mutedOnLostDisplays.value)

            source.connect(null)
            runCurrent()
            got += surfaces.mutedOnLostDisplays.value
            surfaces.release(task)
            got += surfaces.mutedOnLostDisplays.value
            val next = FakeHelperCore(pid = 101)
            connected(next)
            got += surfaces.mutedOnLostDisplays.value
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            connected(FakeHelperCore(pid = 102))
            got += surfaces.mutedOnLostDisplays.value

            val mail = setOf("com.mail")
            assertEquals(listOf(emptySet(), mail, mail, emptySet(), emptySet<String>()), got)
        }

    /**
     * com.mail started on [task]'s display of a helper of its own, then [unmuted] through
     * [HelperSurfaces] after [breakIt] changed how the helper answers, then the helper disconnects:
     * what [HelperSurfaces.mutedOnLostDisplays] reports, and whether com.mail is muted in the end.
     */
    private suspend fun TestScope.reportedOnceLost(
        breakIt: FakeHelperCore.() -> Unit,
        unmuted: suspend HelperSurfaces.() -> Unit,
    ): String {
        val source = FakeSource()
        val helper = FakeHelperCore(pid = 300)
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(helper)
        runCurrent()
        val display = surfaces.ready(task)
        surfaces.started(task, "com.mail")
        helper.top[display.displayId] = 77
        helper.apply(breakIt)
        surfaces.unmuted()
        source.connect(null)
        runCurrent()
        return "reported ${surfaces.mutedOnLostDisplays.value}, muted ${helper.muted["com.mail"]}"
    }

    @Test
    fun aLostDisplayReportsEveryPackageNotConfirmedUnmuted() =
        runTest {
            // WP14 r2 S4: one unmuted for the handoff is not reported; one whose unmute the helper
            // refused or did not answer is, though forgotten.
            val refused: FakeHelperCore.() -> Unit = { muteAnswer = { _, muted -> muted } }
            val unanswered: FakeHelperCore.() -> Unit = {
                onCall = { call ->
                    if (call == "setAudioMuted com.mail false") {
                        throw HelperCallException("$call: the helper is gone", IllegalStateException("gone"))
                    }
                }
            }
            val got =
                listOf(
                    "handed to the user: " + reportedOnceLost({}) { handToUser(task, HandoffKind.LOGIN) },
                    "shown on main, refused: " + reportedOnceLost(refused) { shownOnMain("com.mail") },
                    "shown on main, not answered: " + reportedOnceLost(unanswered) { shownOnMain("com.mail") },
                )

            assertEquals(
                listOf(
                    "handed to the user: reported [], muted false",
                    "shown on main, refused: reported [com.mail], muted true",
                    "shown on main, not answered: reported [com.mail], muted true",
                ),
                got,
            )
        }

    @Test
    fun aMuteTheHelperDidNotAnswerIsReportedOnceTheDisplayIsLost() =
        runTest {
            // WP14 r3 S-2: a helper that died in the call may have muted it, and one that was killed
            // does not restore it.
            val source = FakeSource()
            val helper = FakeHelperCore(pid = 300)
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(helper)
            runCurrent()
            surfaces.ready(task)
            helper.onCall = { call ->
                if (call == "setAudioMuted com.mail true") {
                    throw HelperCallException("$call: the helper is gone", IllegalStateException("gone"))
                }
            }

            surfaces.started(task, "com.mail")
            source.connect(null)
            runCurrent()

            assertEquals(setOf("com.mail"), surfaces.mutedOnLostDisplays.value)
        }

    // handToUser (C4, C10, C14)

    @Test
    fun aHandoffMovesTheTopAppToTheMainDisplayAndLiftsItsMutes() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77

            val ticket = surfaces.handToUser(task, HandoffKind.PAYMENT)

            assertEquals(HandoffTicket(task, HandoffKind.PAYMENT, display, "77"), ticket)
            assertEquals(77, helper.top[0])
            assertEquals(mapOf("com.mail" to false), helper.muted)
        }

    @Test
    fun aSecondHandoffOrOneWithNothingToMoveFailsBeforeAnythingMoves() =
        runTest {
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()
            val first = surfaces.ready(task)
            val second = surfaces.ready(other)
            helper.top[first.displayId] = 77
            helper.top[second.displayId] = 78
            surfaces.handToUser(task, HandoffKind.LOGIN)
            val moves = helper.calls.count { it.startsWith("moveTask") }

            val busy = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) }
            surfaces.release(task)
            helper.top.remove(second.displayId)
            val empty = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) }
            val none = unavailableBy { surfaces.handToUser(TaskId("t3"), HandoffKind.LOGIN) }

            assertEquals("another app is with the user; one handoff at a time", busy)
            assertEquals("no app is open on the agent display", empty)
            assertEquals("the task has no agent display", none)
            assertEquals(moves, helper.calls.count { it.startsWith("moveTask") })
        }

    @Test
    fun aRefusedMoveIsUnavailableOnlyWhileTheAppIsStillOnTop() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            helper.top[display.displayId] = 77
            helper.move = { _, _ -> false }

            val stayed = failure { surfaces.handToUser(task, HandoffKind.LOGIN) }
            helper.move = { _, _ -> false.also { helper.top[display.displayId] = 78 } }
            val unclear = failure { surfaces.handToUser(task, HandoffKind.LOGIN) }
            helper.onCall = { if (it.startsWith("moveTask")) helper.fail = "the helper is gone" }
            val unanswered = failure { surfaces.handToUser(task, HandoffKind.LOGIN) }

            assertTrue(stayed is ScreenUnavailableException)
            assertEquals("the helper did not move the app to the main display", stayed.message)
            assertFalse("not known to be unmoved", unclear is ScreenUnavailableException)
            assertFalse("not known to be unmoved", unanswered is ScreenUnavailableException)
        }

    /**
     * [task]'s app 77 handed over with a cancellation that lands while the helper moves it, from a
     * caller on [io] or on another dispatcher; [other] has app 78 open on a display of its own.
     * The surfaces, [task]'s display, and the ticket the caller got.
     */
    private suspend fun TestScope.cancelledDuringTheMove(
        callerOnIo: Boolean,
    ): Triple<HelperSurfaces, SurfaceRef, HandoffTicket?> {
        val io = StandardTestDispatcher(testScheduler)
        val surfaces = surfaces(SurfaceConfig(maxDisplays = 2), io)
        connected()
        val display = surfaces.ready(task)
        helper.top[display.displayId] = 77
        helper.top[surfaces.ready(other).displayId] = 78
        var got: HandoffTicket? = null
        lateinit var caller: Job
        helper.onCall = { if (it == "moveTask 77 0") caller.cancel() }
        caller =
            launch(if (callerOnIo) io else EmptyCoroutineContext) {
                got = surfaces.handToUser(task, HandoffKind.LOGIN)
            }
        caller.join()
        helper.onCall = {}
        assertTrue("the caller was cancelled", caller.isCancelled)
        return Triple(surfaces, display, got)
    }

    @Test
    fun aCallerOffIoCancelledDuringTheMoveDropsTheHandoff() =
        runTest {
            // WP14 r3 S-1: its ticket goes as withContext ends; the app is with the user, its mutes
            // lifted, as if the user had opened it on the main display.
            val (surfaces, display, got) = cancelledDuringTheMove(callerOnIo = false)
            val onMain = helper.top[0]
            val handed = surfaces.displayOf(task)?.handed
            val another = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) } ?: "handed over"
            val madeUp = HandoffTicket(task, HandoffKind.LOGIN, display, "77")
            val back = unavailableBy { surfaces.takeBack(madeUp) } ?: "taken back"

            assertEquals(
                "got null, on main 77, handed null, another task: handed over, a ticket made up: $NOT_OPEN",
                "got ${got?.token}, on main $onMain, handed $handed, another task: $another, a ticket made up: $back",
            )
        }

    @Test
    fun aCallerOnIoCancelledDuringTheMoveGetsItsTicketAndTheHandoffStaysOpen() =
        runTest {
            val (surfaces, _, got) = cancelledDuringTheMove(callerOnIo = true)
            val handed = surfaces.displayOf(task)?.handed
            val whileOpen = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) } ?: "handed over"
            val ticket = checkNotNull(got) { "the caller on io got no ticket" }
            val back = surfaces.takeBack(ticket)
            val onceBack = unavailableBy { surfaces.handToUser(other, HandoffKind.LOGIN) } ?: "handed over"

            assertEquals(
                "got 77, handed 77, another task: another app is with the user; one handoff at a time, " +
                    "back on 12, then another task: handed over",
                "got ${ticket.token}, handed $handed, another task: $whileOpen, back on ${back.displayId}, " +
                    "then another task: $onceBack",
            )
        }

    // takeBack (C5, C8)

    @Test
    fun aTakeBackMovesTheAppBackWaitsForItOnTopAndMutesItAgain() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            // The task shows on top 300 ms after the move.
            helper.move = { taskId, displayId ->
                backgroundScope.launch {
                    delay(300)
                    helper.top[displayId] = taskId
                }
                true
            }

            val back = surfaces.takeBack(ticket)

            assertEquals(display, back)
            assertEquals(300, testScheduler.currentTime)
            assertEquals(mapOf("com.mail" to true), helper.muted)
        }

    @Test
    fun aTicketOfAnotherTaskOrDisplayIsRefusedWithoutAMove() =
        runTest {
            val surfaces = surfaces()
            connected()
            val display = surfaces.ready(task)
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            val moves = helper.calls.count { it.startsWith("moveTask") }

            val forged =
                listOf(
                    ticket.copy(token = "78"),
                    ticket.copy(token = "not a task"),
                    ticket.copy(from = SurfaceRef(99, SurfaceKind.AGENT)),
                    ticket.copy(task = other),
                ).map { unavailableBy { surfaces.takeBack(it) } }

            assertEquals(
                listOf(
                    NOT_OPEN,
                    NOT_OPEN,
                    NOT_OPEN,
                    "the task has no agent display",
                ),
                forged,
            )
            assertEquals(moves, helper.calls.count { it.startsWith("moveTask") })
            assertEquals(display, surfaces.takeBack(ticket))
        }

    // Configuration and shape (design §3.5)

    @Test
    fun theAgentDisplayIsPortraitTheSameSizeInDpAndAtMostTheWidthAllowed() {
        assertEquals(DisplayShape(1080, 2340, 420), DisplayShape.agentFor(DisplayShape(1440, 3120, 560), 1080))
        assertEquals(DisplayShape(1080, 2340, 420), DisplayShape.agentFor(DisplayShape(3120, 1440, 560), 1080))
        assertEquals(DisplayShape(720, 1600, 320), DisplayShape.agentFor(DisplayShape(720, 1600, 320), 1080))
        assertEquals(DisplayShape(64, 4096, 60), DisplayShape.agentFor(DisplayShape(10, 9000, 10), 1080))
    }

    @Test
    fun aBadConfigurationFailsWhenItIsBuilt() {
        val bad =
            listOf(
                { SurfaceConfig(maxDisplays = 0) },
                { SurfaceConfig(maxWidthPx = 63) },
                { SurfaceConfig(maxWidthPx = 4_097) },
                { SurfaceConfig(pollMs = 0) },
                { SurfaceConfig(appearWaitMs = 50) },
                { SurfaceConfig(takeBackWaitMs = 10) },
                { SurfaceConfig(probeWindowWaitMs = 49) },
                { SurfaceConfig(helperProbeMs = 0) },
                { SurfaceConfig(capabilityWaitMs = 5_999) },
                { SurfaceConfig(probeWindowWaitMs = 3_001) },
                { SurfaceConfig(spillWindowMs = 999) },
                { SurfaceConfig(spillWindowMs = 30_001) },
                { SurfaceConfig(ownLaunchValidMs = 0) },
                { SurfaceConfig(ownLaunchValidMs = 30_001) },
            )
        val accepted = bad.withIndex().filter { (_, make) -> runCatching(make).isSuccess }.map { it.index }

        assertEquals(emptyList<Int>(), accepted)
        SurfaceConfig(maxDisplays = 2, maxWidthPx = 64, pollMs = 1)
        SurfaceConfig(capabilityWaitMs = 6_000)
        SurfaceConfig(spillWindowMs = 1_000)
        SurfaceConfig(spillWindowMs = 30_000)
        SurfaceConfig(ownLaunchValidMs = 1)
        SurfaceConfig(ownLaunchValidMs = 30_000)
    }

    private companion object {
        const val NO_HELPER = "the privileged helper is not connected"
        const val NOT_OPEN = "this handoff is not open: taken back already, or not this task's"
    }
}
