package dev.phoneagent.app.helper

import dev.phoneagent.privileged.handoff.AppBuild
import dev.phoneagent.privileged.handoff.HandoffBundles
import dev.phoneagent.privileged.handoff.HandoffContract
import dev.phoneagent.privileged.handoff.HandoffNonces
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
import kotlin.concurrent.thread

/**
 * [HelperClient.checkAlive]: a helper that died while this app could not hear of it (a frozen
 * process gets its death notices late) is found when the app asks, and only once.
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

    private fun connect(
        helper: FakeHelper,
        helperPid: Int = pid,
    ) {
        val nonce = Nonces.random()
        assertTrue(client.arm(Nonces.sha256Hex(nonce), shell).getBoolean(HandoffContract.KEY_ACCEPTED))
        val offer = HelperOffer(shell, helperPid, true, nonce, build.apkPath, build.versionCode)
        val reply = client.offer(HandoffBundles.offer(helper, offer), shell, helperPid)
        assertTrue(HandoffBundles.readReply(reply) is HandoffBundles.Reply.Accepted)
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
        old.onPing = {
            thread(isDaemon = true) {
                connect(new, pid + 1)
                admitted.countDown()
            }
            assertTrue("the handoff waited for the ping", admitted.await(WAIT_SECONDS, TimeUnit.SECONDS))
        }

        client.checkAlive()

        assertEquals(HelperState.Connected(new, pid + 1), client.state)
        assertEquals("the replaced helper is not taken for dead", emptyList<Any>(), launches.toList())
    }

    private companion object {
        const val NOW = 1_000L
        const val BOOT = 7
        const val WAIT_SECONDS = 5L
    }
}
