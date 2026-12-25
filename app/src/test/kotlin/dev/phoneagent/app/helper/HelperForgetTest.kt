package dev.phoneagent.app.helper

import android.os.Bundle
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * [HelperClient.forgetHelpers], for when the user unpairs: no helper stays connected or can hand
 * off again with a nonce from before, including one whose handoff was in progress.
 */
@RunWith(RobolectricTestRunner::class)
class HelperForgetTest {
    private class MemoryStore : NonceStore {
        @Volatile
        var slots = NonceSlots()

        override fun load(): NonceSlots = slots

        /** Called instead of saving, when set. */
        var saving: (() -> Unit)? = null

        override fun save(slots: NonceSlots) {
            saving?.invoke()
            this.slots = slots
        }
    }

    private val shell = HandoffContract.SHELL_UID
    private val pid = FakeHelper.PID
    private val build = AppBuild(versionCode = 10001, apkPath = "/data/app/~~a==/dev.phoneagent-b==/base.apk")
    private val store = MemoryStore()
    private val launches = CopyOnWriteArrayList<HelperState.NeedsLaunch>()
    private val client = newClient()
    private val seen = CopyOnWriteArrayList<HelperState>()

    /** A client of the same stored nonces, as in the next app process. */
    private fun newClient() = HelperClient(HandoffNonces(store, { NOW }, { BOOT }), { build }) { launches += it }

    private fun helper(helperPid: Int = pid) = FakeHelper(reportedIdentity = intArrayOf(shell, helperPid))

    private fun armed(to: HelperClient = client): String =
        Nonces.random().also {
            assertTrue(to.arm(Nonces.sha256Hex(it), shell).getBoolean(HandoffContract.KEY_ACCEPTED))
        }

    private fun offer(
        helper: FakeHelper,
        nonce: String,
        helperPid: Int = pid,
        to: HelperClient = client,
    ): Bundle =
        to.offer(
            HandoffBundles.offer(helper, HelperOffer(shell, helperPid, true, nonce, build.apkPath, build.versionCode)),
            shell,
            helperPid,
        )

    private fun Bundle.accepted(): HandoffBundles.Reply.Accepted =
        HandoffBundles.readReply(this) as HandoffBundles.Reply.Accepted

    private fun Bundle.rejected(): String? = (HandoffBundles.readReply(this) as? HandoffBundles.Reply.Rejected)?.reason

    @Test
    fun theConnectedHelperIsToldToStopAndItsDeathAsksForNoLaunch() {
        val helper = helper()
        offer(helper, armed()).accepted()
        client.addListener { seen += it }

        client.forgetHelpers()

        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(listOf<HelperState>(HelperState.NotConnected), seen.toList())
        assertEquals(1, helper.calls.count { it == "shutdown" })
        helper.die()
        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(1, seen.size)
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
    }

    @Test
    fun aLivenessCheckAfterForgettingAsksTheDroppedHelperNothing() {
        val helper = helper()
        offer(helper, armed()).accepted()
        client.forgetHelpers()
        helper.vanish()

        client.checkAlive()

        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(0, helper.pings)
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
    }

    @Test
    fun noNonceFromBeforeAdmitsAHelperEvenInTheNextAppProcess() {
        val connected = helper()
        val resume = offer(connected, armed()).accepted().nextNonce
        val armedNonce = armed()
        val launchNonce = client.issueLaunchNonce()

        client.forgetHelpers()

        assertEquals(NonceSlots(), store.slots)
        val next = newClient()
        for ((what, nonce) in listOf("resume" to resume, "armed" to armedNonce, "launch" to launchNonce)) {
            assertEquals(what, HandoffReject.BAD_NONCE.name, offer(helper(), nonce, to = next).rejected())
        }
        assertEquals(HelperState.NotConnected, next.state)
    }

    @Test
    fun theHelperIsToldToStopBeforeTheNoncesGoWhichMayFailAndGoTheNextTime() {
        val helper = helper()
        val resume = offer(helper, armed()).accepted().nextNonce
        val toldToStop = mutableListOf<Boolean>()
        store.saving = {
            toldToStop += "shutdown" in helper.calls
            error("the disk is full")
        }

        val failed = assertThrows(IllegalStateException::class.java) { client.forgetHelpers() }

        assertEquals("the disk is full", failed.message)
        assertEquals(listOf(true), toldToStop)
        assertEquals(HelperState.NotConnected, client.state)
        helper.die()
        assertEquals(emptyList<HelperState.NeedsLaunch>(), launches.toList())
        store.saving = null
        client.forgetHelpers()
        assertEquals(NonceSlots(), store.slots)
        assertEquals(HandoffReject.BAD_NONCE.name, offer(helper(), resume).rejected())
    }

    @Test
    fun theNoncesGoAlsoWhenTellingTheHelperToStopFails() {
        val helper = helper()
        offer(helper, armed()).accepted()
        helper.onAsBinder = { error("not foreseen") }

        assertThrows(IllegalStateException::class.java) { client.forgetHelpers() }

        assertEquals(NonceSlots(), store.slots)
    }

    @Test
    fun aHelperThatDiedIsForgottenWithoutAnotherLaunchRequest() {
        val helper = helper()
        offer(helper, armed()).accepted()
        client.addListener { seen += it }
        helper.die()
        val died = HelperState.NeedsLaunch(HelperState.LaunchReason.HelperDied, pid)

        client.forgetHelpers()

        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(listOf(died, HelperState.NotConnected), seen.toList())
        assertEquals(listOf(died), launches.toList())
    }

    @Test
    fun withNothingConnectedOnlyTheNoncesGo() {
        armed()
        client.addListener { seen += it }

        client.forgetHelpers()

        assertEquals(NonceSlots(), store.slots)
        assertEquals(HelperState.NotConnected, client.state)
        assertEquals("no change to deliver", emptyList<HelperState>(), seen.toList())
    }

    /**
     * The handoff of [new] is stopped after its admission was saved and before the client took
     * [new] as its connection. Forgetting meanwhile must still leave nothing connected.
     */
    @Test
    fun aHelperAdmittedWhileTheUserUnpairsDoesNotStayConnected() {
        val old = helper()
        offer(old, armed()).accepted()
        val new = helper(pid + 1)
        val newNonce = armed()
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        var pausedAfterTheSave = false
        old.onAsBinder = {
            old.onAsBinder = {}
            pausedAfterTheSave = store.slots.resumePid == pid + 1 && client.state == HelperState.Connected(old, pid)
            paused.countDown()
            release.awaitBounded()
        }
        withWorkers(open = release::countDown) { workers ->
            workers.start("offering") { offer(new, newNonce, pid + 1).accepted() }
            paused.awaitBounded()
            workers.start("forgetting") { client.forgetHelpers() }.awaitBlockedOrDone()
        }

        assertTrue("the handoff was not stopped between its save and taking the helper", pausedAfterTheSave)
        assertEquals(HelperState.NotConnected, client.state)
        assertEquals(NonceSlots(), store.slots)
        assertTrue("the admitted helper is told to stop", "shutdown" in new.calls)
        assertTrue("the replaced helper is told to stop", "shutdown" in old.calls)
    }

    /**
     * When forgetting returns, the helper replaced by a handoff that was in progress was told to
     * stop too: the caller goes on to forget the pairing with no helper of ours left running.
     */
    @Test
    fun forgettingReturnsOnceTheHelperReplacedByAHandoffInProgressWasToldToStop() {
        val old = helper()
        offer(old, armed()).accepted()
        val new = helper(pid + 1)
        val newNonce = armed()
        val delivering = CountDownLatch(1)
        val release = CountDownLatch(1)
        client.addListener { changed ->
            if (changed == HelperState.Connected(new, pid + 1)) {
                delivering.countDown()
                release.awaitBounded()
            }
        }
        var oldToldToStop: Boolean? = null
        withWorkers(open = release::countDown) { workers ->
            workers.start("offering") { offer(new, newNonce, pid + 1).accepted() }
            delivering.awaitBounded()
            workers
                .start("forgetting") {
                    client.forgetHelpers()
                    oldToldToStop = "shutdown" in old.calls
                }.awaitBlockedOrDone()
        }

        assertEquals(true, oldToldToStop)
        assertEquals(HelperState.NotConnected, client.state)
        assertTrue("shutdown" in new.calls)
    }

    /** Refused before it changes anything: the helper keeps the nonce it resumes with. */
    @Test
    fun forgettingFromAListenerOfAHandoffFailsAndChangesNothing() {
        val helper = helper()
        val failures = CopyOnWriteArrayList<Throwable>()
        val slots = CopyOnWriteArrayList<NonceSlots>()
        client.addListener { changed ->
            if (changed is HelperState.Connected) {
                slots += store.slots
                try {
                    client.forgetHelpers()
                } catch (e: IllegalStateException) {
                    failures += e
                }
                slots += store.slots
            }
        }

        val resume = offer(helper, armed()).accepted().nextNonce

        assertEquals(1, failures.size)
        assertEquals("the stored nonces before and after", 1, slots.distinct().size)
        assertEquals(HelperState.Connected(helper, pid), client.state)
        assertFalse("shutdown" in helper.calls)
        assertEquals(resume, store.slots.resume)
        offer(helper, resume, to = newClient()).accepted()
    }

    @Test
    fun forgettingFromAListenerOfADeathFailsAndChangesNothing() {
        val helper = helper()
        offer(helper, armed()).accepted()
        val failures = CopyOnWriteArrayList<Throwable>()
        client.addListener { changed ->
            if (changed is HelperState.NeedsLaunch) {
                try {
                    client.forgetHelpers()
                } catch (e: IllegalStateException) {
                    failures += e
                }
            }
        }
        val slots = store.slots

        helper.die()

        val died = HelperState.NeedsLaunch(HelperState.LaunchReason.HelperDied, pid)
        assertEquals(1, failures.size)
        assertEquals(slots, store.slots)
        assertEquals(died, client.state)
        assertEquals(listOf(died), launches.toList())
    }

    @Test
    fun forgettingFromALaunchRequestFailsAndChangesNothing() {
        val failures = CopyOnWriteArrayList<Throwable>()
        lateinit var requesting: HelperClient
        requesting =
            HelperClient(HandoffNonces(store, { NOW }, { BOOT }), { build }) {
                try {
                    requesting.forgetHelpers()
                } catch (e: IllegalStateException) {
                    failures += e
                }
            }
        val helper = helper()
        offer(helper, armed(requesting), to = requesting).accepted()
        val slots = store.slots

        helper.die()

        assertEquals(1, failures.size)
        assertEquals(slots, store.slots)
        assertEquals(HelperState.NeedsLaunch(HelperState.LaunchReason.HelperDied, pid), requesting.state)
    }

    private companion object {
        const val NOW = 1_000L
        const val BOOT = 7
    }
}
