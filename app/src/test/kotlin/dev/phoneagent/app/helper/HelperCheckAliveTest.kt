package dev.phoneagent.app.helper

import dev.phoneagent.privileged.handoff.AppBuild
import dev.phoneagent.privileged.handoff.HandoffBundles
import dev.phoneagent.privileged.handoff.HandoffContract
import dev.phoneagent.privileged.handoff.HandoffNonces
import dev.phoneagent.privileged.handoff.HandoffReject
import dev.phoneagent.privileged.handoff.HelperOffer
import dev.phoneagent.privileged.handoff.NonceSlots
import dev.phoneagent.privileged.handoff.NonceStore
import dev.phoneagent.privileged.handoff.Nonces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [HelperClient.checkAlive]: a helper that died while this app could not hear of it (a frozen
 * process gets its death notices late) is found when the app asks, only once, and is told to stop
 * in case it runs after all; a ping that fails while the helper runs is not taken for its death.
 */
@RunWith(RobolectricTestRunner::class)
class HelperCheckAliveTest {
    private class MemoryStore : NonceStore {
        @Volatile
        var slots = NonceSlots()

        override fun load(): NonceSlots = slots

        override fun save(slots: NonceSlots) {
            this.slots = slots
        }
    }

    private val shell = HandoffContract.SHELL_UID
    private val pid = FakeHelper.PID
    private val build = AppBuild(versionCode = 10001, apkPath = "/data/app/~~a==/dev.phoneagent-b==/base.apk")
    private val launches = CopyOnWriteArrayList<HelperState.NeedsLaunch>()
    private val client = HelperClient(HandoffNonces(MemoryStore(), { NOW }, { BOOT }), { build }) { launches += it }
    private val seen = CopyOnWriteArrayList<HelperState>()
    private val died = HelperState.NeedsLaunch(HelperState.LaunchReason.HelperDied, pid)

    private fun helper(helperPid: Int = pid) = FakeHelper(reportedIdentity = intArrayOf(shell, helperPid))

    private fun offer(
        helper: FakeHelper,
        nonce: String,
        helperPid: Int = pid,
    ): HandoffBundles.Reply {
        val offer = HelperOffer(shell, helperPid, true, nonce, build.apkPath, build.versionCode)
        return HandoffBundles.readReply(client.offer(HandoffBundles.offer(helper, offer), shell, helperPid))
    }

    /** Arms a nonce, hands [helper] off with it and returns the nonce it resumes with. */
    private fun connect(
        helper: FakeHelper,
        helperPid: Int = pid,
    ): String {
        val nonce = Nonces.random()
        assertTrue(client.arm(Nonces.sha256Hex(nonce), shell).getBoolean(HandoffContract.KEY_ACCEPTED))
        val reply = offer(helper, nonce, helperPid)
        assertTrue(reply is HandoffBundles.Reply.Accepted)
        return (reply as HandoffBundles.Reply.Accepted).nextNonce
    }

    private fun connectedAndWatched(): FakeHelper =
        helper().also {
            connect(it)
            client.addListener { changed -> seen += changed }
        }

    @Test
    fun aHelperThatStoppedAnsweringBeforeItsDeathNoticeArrivedIsHandledAsDead() {
        val helper = connectedAndWatched()
        helper.vanish()

        client.checkAlive()

        assertEquals(died, client.state)
        assertEquals(listOf(died), seen.toList())
        assertEquals(listOf(died), launches.toList())
    }

    /**
     * Handled as dead, the helper is told to stop before a launch is requested, and refused if it
     * hands off again: should it run after all, it neither stays nor comes back.
     */
    @Test
    fun aHelperHandledAsDeadIsToldToStopBeforeALaunchIsRequestedAndCannotComeBack() {
        val helper = helper()
        val resume = connect(helper)
        val toldToStopBefore = CopyOnWriteArrayList<Boolean>()
        client.addListener { changed ->
            seen += changed
            if (changed is HelperState.NeedsLaunch) toldToStopBefore += "shutdown" in helper.calls
        }
        helper.vanish()

        client.checkAlive()

        assertEquals(listOf(died), seen.toList())
        assertEquals(listOf(true), toldToStopBefore.toList())
        assertEquals(listOf(died), launches.toList())
        assertEquals(1, helper.calls.count { it == "shutdown" })
        assertEquals(HandoffBundles.Reply.Rejected(HandoffReject.BAD_NONCE.name), offer(helper, resume))
        assertEquals(died, client.state)
    }

    /** A ping also fails while the helper runs (a full Binder buffer); that is not a death. */
    @Test
    fun aHelperWhosePingFailsWhileItsBinderLivesStaysConnected() {
        val helper = connectedAndWatched()
        helper.pingFails = true

        client.checkAlive()

        assertEquals(HelperState.Connected(helper, pid), client.state)
        assertEquals(emptyList<HelperState>(), seen.toList())
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
        client.forgetHelpers()
        assertEquals("forgetting tells it to stop", 1, helper.calls.count { it == "shutdown" })
    }

    @Test
    fun aHelperWhosePingFailsWhileItsBinderLivesCannotDisplaceItsReplacement() {
        val old = helper()
        val resume = connect(old)
        old.pingFails = true
        client.checkAlive()
        val new = helper(pid + 1)

        connect(new, pid + 1)

        assertEquals(1, old.calls.count { it == "shutdown" })
        assertEquals(HandoffBundles.Reply.Rejected(HandoffReject.BAD_NONCE.name), offer(old, resume))
        assertEquals(HelperState.Connected(new, pid + 1), client.state)
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
    }

    /**
     * Forgetting while a check handles the helper as dead waits for it: when forgetting returns,
     * that helper was told to stop.
     */
    @Test
    fun forgettingWhileACheckHandlesTheHelperAsDeadReturnsOnceItWasToldToStop() {
        val helper = connectedAndWatched()
        helper.vanish()
        val handling = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The first use of the helper's Binder after the ping is where the check drops it.
        helper.onPing = {
            helper.onAsBinder = {
                helper.onAsBinder = {}
                handling.countDown()
                release.awaitBounded()
            }
        }
        var toldToStop: Boolean? = null
        val checking = Worker("checking") { client.checkAlive() }
        val forgetting: Worker
        try {
            handling.awaitBounded()
            forgetting =
                Worker("forgetting") {
                    client.forgetHelpers()
                    toldToStop = "shutdown" in helper.calls
                }
            forgetting.awaitBlockedOrDone()
        } finally {
            release.countDown()
        }
        checking.joinBounded()
        forgetting.joinBounded()

        assertEquals(true, toldToStop)
        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(listOf(died, HelperState.NotConnected), seen.toList())
    }

    @Test
    fun aHelperThatAnswersStaysConnected() {
        val helper = connectedAndWatched()

        client.checkAlive()

        assertEquals(HelperState.Connected(helper, pid), client.state)
        assertEquals(emptyList<HelperState>(), seen.toList())
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
        assertEquals("asked once", 1, helper.pings)
    }

    @Test
    fun theDeathNoticeAfterACheckChangesNothingMore() {
        val helper = connectedAndWatched()
        helper.vanish()
        client.checkAlive()

        helper.die()

        assertEquals(died, client.state)
        assertEquals(listOf(died), seen.toList())
        assertEquals(listOf(died), launches.toList())
    }

    @Test
    fun aCheckAfterTheDeathNoticeChangesNothingMore() {
        val helper = connectedAndWatched()
        helper.die()

        client.checkAlive()

        assertEquals(died, client.state)
        assertEquals(listOf(died), seen.toList())
        assertEquals(listOf(died), launches.toList())
        assertEquals("nothing is connected to ask", 0, helper.pings)
    }

    @Test
    fun withoutAConnectedHelperNothingChanges() {
        client.addListener { seen += it }

        client.checkAlive()

        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(emptyList<HelperState>(), seen.toList())
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
    }

    @Test
    fun aHelperAdmittedWhileTheOldOneIsAskedStaysConnected() {
        val old = connectedAndWatched()
        val new = helper(pid + 1)
        old.vanish()
        old.onPing = { connect(new, pid + 1) }

        client.checkAlive()

        assertEquals(HelperState.Connected(new, pid + 1), client.state)
        assertEquals(listOf<HelperState>(HelperState.Connected(new, pid + 1)), seen.toList())
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
    }

    /** A helper slow to answer the ping holds up no handoff: the client asks it without its lock. */
    @Test
    fun aHandoffGoesAheadWhileTheHelperIsAsked() {
        val old = connectedAndWatched()
        val new = helper(pid + 1)
        val admitted = CountDownLatch(1)
        var handoff: Worker? = null
        old.onPing = {
            handoff =
                Worker("handoff") {
                    connect(new, pid + 1)
                    admitted.countDown()
                }
            assertTrue("the handoff waited for the ping", admitted.await(WORKER_WAIT_SECONDS, TimeUnit.SECONDS))
        }

        client.checkAlive()

        checkNotNull(handoff) { "not asked" }.joinBounded()
        assertEquals(HelperState.Connected(new, pid + 1), client.state)
        assertEquals("the replaced helper is not taken for dead", emptyList<Any>(), launches.toList())
    }

    private companion object {
        const val NOW = 1_000L
        const val BOOT = 7
    }
}
