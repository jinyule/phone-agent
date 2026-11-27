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
     * Handled as dead, the helper is told to stop before the checking thread delivers the launch
     * request, and refused if it hands off again: should it run after all, it neither stays nor comes
     * back.
     */
    @Test
    fun aHelperHandledAsDeadIsToldToStopBeforeTheCheckDeliversTheLaunchRequestAndCannotComeBack() {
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

    /**
     * A thread already delivering changes delivers the launch request of a helper found dead while the
     * check is still telling it to stop: the request is made once, the helper is told to stop, and it
     * cannot come back.
     */
    @Test
    fun aLaunchRequestDeliveredByAnotherThreadIsMadeOnceAndTheHelperFoundDeadCannotComeBack() {
        val old = helper()
        connect(old)
        val newPid = pid + 1
        val replacement = helper(newPid)
        val replacementDied = HelperState.NeedsLaunch(HelperState.LaunchReason.HelperDied, newPid)
        val delivering = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val retiring = CountDownLatch(1)
        val retire = CountDownLatch(1)
        client.addListener { changed ->
            if (changed == died) {
                delivering.countDown()
                goOn.awaitBounded()
            }
        }
        // Where the check stops following the helper, before it tells it to stop.
        replacement.onUnlink = {
            retiring.countDown()
            retire.awaitBounded()
        }
        val open = {
            goOn.countDown()
            retire.countDown()
        }
        val resume =
            withWorkers(open) { workers ->
                // Delivers the old helper's death, and waits in the listener.
                val deliverer = workers.start("delivering") { old.die() }
                delivering.awaitBounded()
                val nonce = connect(replacement, newPid)
                replacement.vanish()
                // Stops in retire.
                workers.start("checking") { client.checkAlive() }
                retiring.awaitBounded()
                goOn.countDown()
                deliverer.joinBounded()
                nonce
            }

        assertEquals(listOf(replacementDied), launches.toList())
        assertEquals(1, replacement.calls.count { it == "shutdown" })
        assertEquals(replacementDied, client.state)
        assertEquals(HandoffBundles.Reply.Rejected(HandoffReject.BAD_NONCE.name), offer(replacement, resume, newPid))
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
        withWorkers(open = release::countDown) { workers ->
            workers.start("checking") { client.checkAlive() }
            handling.awaitBounded()
            workers
                .start("forgetting") {
                    client.forgetHelpers()
                    toldToStop = "shutdown" in helper.calls
                }.awaitBlockedOrDone()
        }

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
        var asked = false
        withWorkers(open = {}) { workers ->
            old.onPing = {
                asked = true
                workers.start("handoff") {
                    connect(new, pid + 1)
                    admitted.countDown()
                }
                assertTrue("the handoff waited for the ping", admitted.await(WORKER_WAIT_SECONDS, TimeUnit.SECONDS))
            }
            client.checkAlive()
        }

        assertTrue("not asked", asked)
        assertEquals(HelperState.Connected(new, pid + 1), client.state)
        assertEquals("the replaced helper is not taken for dead", emptyList<Any>(), launches.toList())
    }

    private companion object {
        const val NOW = 1_000L
        const val BOOT = 7
    }
}
