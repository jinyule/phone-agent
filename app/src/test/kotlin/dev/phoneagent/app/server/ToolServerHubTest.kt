package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.http.ToolServerConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket

/** The process's MCP server, run by its settings and its pairing for as long as it is served. */
@RunWith(AndroidJUnit4::class)
class ToolServerHubTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot()
    private val hub = ToolServerHub(context, store, slot)
    private val serving = Serving(hub)
    private val port = freePort()

    @After
    fun stop() {
        serving.close()
    }

    private fun serve(): Job = serving.start()

    private fun awaitState(expected: ServerState) {
        waitUntil { hub.state.value == expected }
        assertEquals(expected, hub.state.value)
    }

    private fun on(port: Int = this.port) = store.save(ToolServerSettings(enabled = true, port = port))

    private fun listening(port: Int = this.port) = ServerState.Listening(port, paused = false)

    private fun pairedAndListening() {
        on()
        store.pair(digestOf(TOKEN))
        serve()
        awaitState(listening())
    }

    @Test
    fun withTheSettingOffNothingListens() {
        store.pair(digestOf(TOKEN))
        serve()
        awaitState(ServerState.Off)
        assertNull(status(TOKEN, port))
        assertNull(slot.served)
    }

    @Test
    fun withNoComputerPairedNothingListens() {
        on()
        serve()
        awaitState(ServerState.Unpaired)
        assertNull(status(TOKEN, port))
    }

    @Test
    fun settingsThatCannotBeReadKeepItFromListening() {
        on()
        store.pair(digestOf(TOKEN))
        context.filesDir.resolve("toolserver/settings.json").writeText("{ not json")
        store.load()
        serve()
        awaitState(ServerState.SettingsBroken)
        assertNull(status(TOKEN, port))
    }

    @Test
    fun onAndPairedItListensOnItsPortForThePairedTokenOnly() {
        pairedAndListening()
        assertEquals(200, status(TOKEN, port))
        assertEquals(401, status(OTHER, port))
    }

    @Test
    fun itReadsTheStoreItselfWhenNobodyHas() {
        ToolServerStore(context.filesDir, context.noBackupFilesDir).run {
            save(ToolServerSettings(enabled = true, port = port))
            pair(digestOf(TOKEN))
        }
        assertEquals(ToolServerState.Loading, store.state.value)
        serve()
        awaitState(listening())
    }

    @Test
    fun theSettingIsOnlyOnOnceSaved() {
        assertFalse(runBlocking { hub.settingOn() })
        assertTrue("read on the way", store.state.value is ToolServerState.Loaded)
        on()
        assertTrue(runBlocking { hub.settingOn() })
        store.save(ToolServerSettings(enabled = true, port = port, confirm = Confirm.REFUSE))
        assertTrue(runBlocking { hub.settingOn() })
    }

    @Test
    fun pairingAgainDropsTheConnectionsOfTheOldPairing() {
        pairedAndListening()
        connect(port).use { held ->
            store.pair(digestOf(OTHER))
            assertTrue("the old pairing's connection is dropped", closedByServer(held))
        }
        awaitState(listening())
        assertEquals("the new token", 200, status(OTHER, port))
        assertEquals("the old token", 401, status(TOKEN, port))
    }

    @Test
    fun anUnpairingTakesEffectOnceSavedBeforeTheServerStartsAnew() {
        pairedAndListening()
        serving.hold().use {
            assertEquals(ShellKeys.OK, shell(ShellPairing.METHOD_UNPAIR).getString(ShellKeys.RESULT))
            assertEquals("the old token", 401, status(TOKEN, port))
            assertEquals("unpaired", status(hub).getString(ShellKeys.STATE))
        }
        awaitState(ServerState.Unpaired)
    }

    @Test
    fun aNewPairingTakesEffectOnceSavedBeforeTheServerStartsAnew() {
        pairedAndListening()
        serving.hold().use {
            assertEquals(ShellKeys.OK, shell(ShellPairing.METHOD_PAIR, digestOf(OTHER)).getString(ShellKeys.RESULT))
            assertEquals("the old token", 401, status(TOKEN, port))
            assertEquals("not served before it starts anew", 401, status(OTHER, port))
            assertEquals("starting", status(hub).getString(ShellKeys.STATE))
        }
        awaitUntil("the new pairing is served") { status(OTHER, port) == 200 }
    }

    @Test
    fun theSameTokenPairedAgainIsServedOnlyByTheNextStart() {
        pairedAndListening()
        serving.hold().use {
            assertEquals(ShellKeys.OK, shell(ShellPairing.METHOD_PAIR, digestOf(TOKEN)).getString(ShellKeys.RESULT))
            assertEquals("not served by the start of the pairing before", 401, status(TOKEN, port))
            assertEquals("starting", status(hub).getString(ShellKeys.STATE))
        }
        awaitUntil("the pairing is served anew") { status(TOKEN, port) == 200 }
    }

    @Test
    fun theSettingTurnedOffTakesEffectOnceSavedBeforeTheServerCloses() {
        pairedAndListening()
        serving.hold().use {
            store.save(ToolServerSettings(enabled = false, port = port))
            assertEquals("the paired token", 401, status(TOKEN, port))
            assertEquals("off", status(hub).getString(ShellKeys.STATE))
        }
        awaitState(ServerState.Off)
    }

    @Test
    fun aSettingTheServerDoesNotReadLeavesTheTokenAndTheStateAsTheyWere() {
        pairedAndListening()
        serving.hold().use {
            store.save(ToolServerSettings(enabled = true, port = port, confirm = Confirm.REFUSE))
            assertEquals(200, status(TOKEN, port))
            assertEquals("listening", status(hub).getString(ShellKeys.STATE))
        }
    }

    private fun shell(
        method: String,
        arg: String? = null,
    ) = ShellPairing(hub).answer(ShellPairing.SHELL_UID, method, arg)

    @Test
    fun startingAnewItIsStartingUntilItListensAgain() {
        pairedAndListening()
        store.pair(digestOf(OTHER))
        awaitState(ServerState.Starting)
        assertTrue("its service still serves", hub.serving)
        awaitState(listening())
    }

    @Test
    fun itIsServingOnlyWhileServed() {
        assertFalse(hub.serving)
        on()
        val job = serve()
        awaitState(ServerState.Unpaired)
        assertTrue(hub.serving)
        job.cancel()
        awaitUntil("no longer serving") { !hub.serving }
        assertEquals(ServerState.Starting, hub.state.value)
    }

    @Test
    fun pairingTheSameTokenAgainStillStartsAnew() {
        pairedAndListening()
        connect(port).use { held ->
            store.pair(digestOf(TOKEN))
            assertTrue(closedByServer(held))
        }
        awaitUntil("served again") { status(TOKEN, port) == 200 }
    }

    @Test
    fun aSettingTheServerDoesNotReadLeavesItRunning() {
        pairedAndListening()
        connect(port).use { held ->
            store.save(ToolServerSettings(enabled = true, port = port, confirm = Confirm.REFUSE))
            Thread.sleep(SETTLE_MS)
            held.getOutputStream().write("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
            assertEquals("answered by the same server", 401, statusOf(held))
        }
    }

    @Test
    fun turningScreenshotsOffStartsItAnew() {
        pairedAndListening()
        connect(port).use { held ->
            store.save(ToolServerSettings(enabled = true, port = port, screenshots = false))
            assertTrue(closedByServer(held))
        }
        awaitUntil("served again") { status(TOKEN, port) == 200 }
    }

    @Test
    fun aNewPortIsListenedOnAndTheOldOneLetGo() {
        pairedAndListening()
        val next = freePort()
        on(next)
        awaitState(listening(next))
        assertEquals(200, status(TOKEN, next))
        assertNull(status(TOKEN, port))
    }

    @Test
    fun aPortAnotherAppHoldsIsShownAsTaken() {
        ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use {
            on()
            store.pair(digestOf(TOKEN))
            serve()
            awaitState(ServerState.PortTaken(port))
        }
        assertNull("the computer's tasks are not served", slot.served)
        val next = freePort()
        on(next)
        awaitState(listening(next))
    }

    @Test
    fun turningTheSettingOffClosesTheServer() {
        pairedAndListening()
        store.save(ToolServerSettings(enabled = false, port = port))
        awaitState(ServerState.Off)
        awaitUntil("closed") { slot.served == null }
        assertNull(status(TOKEN, port))
    }

    @Test
    fun unpairingClosesTheServer() {
        pairedAndListening()
        store.unpair()
        awaitState(ServerState.Unpaired)
        awaitUntil("closed") { slot.served == null }
        assertNull(status(TOKEN, port))
    }

    @Test
    fun whenItIsNoLongerServedTheServerCloses() {
        on()
        store.pair(digestOf(TOKEN))
        val job = serve()
        awaitState(listening())
        job.cancel()
        awaitUntil("closed") { !hub.serving }
        assertEquals(ServerState.Starting, hub.state.value)
        assertNull(status(TOKEN, port))
        assertNull(slot.served)
    }

    @Test
    fun aSecondServeAnswersOnTheSamePortAfterTheFirstEnds() {
        on()
        store.pair(digestOf(TOKEN))
        val first = serve()
        awaitState(listening())
        serve()
        first.cancel()
        awaitUntil("the replacement server answers", REPLACEMENT_TIMEOUT_NS) {
            first.isCompleted && status(TOKEN, port) == 200
        }
    }

    @Test
    fun theComputersTasksAreServedWhileItListens() {
        pairedAndListening()
        val served = requireNotNull(slot.served) { "the computer's tasks are served" }
        runBlocking { served.pause() }
        awaitState(ServerState.Listening(port, paused = true))
        hub.allow()
        awaitState(listening())
    }

    @Test
    fun connectionsPastTheLimitAreTurnedAwayAndCounted() {
        pairedAndListening()
        val held = List(SERVED) { connect(port) }
        try {
            connect(port).use { extra -> assertEquals(503, statusOf(extra)) }
            assertEquals(ServerCounts(turnedAway = 1), hub.counts.value)
        } finally {
            held.forEach { it.close() }
        }
    }

    @Test
    fun droppedConnectionsAndFailedAcceptsAreCounted() {
        hub.events.dropped()
        hub.events.acceptFailed("java.io.IOException")
        hub.events.acceptFailed("java.io.IOException")
        assertEquals(ServerCounts(dropped = 1, acceptFailed = 2), hub.counts.value)
    }

    @Test
    fun aTaskRefusesWhatNeedsConfirmingUnlessTheSettingsSayToAsk() {
        val asked = ToolServerSettings(confirm = Confirm.ON_PHONE)
        val refused = ToolServerSettings(confirm = Confirm.REFUSE)
        assertFalse(unattendedIn(ToolServerState.Loaded(asked, Pairing.None)))
        assertTrue(unattendedIn(ToolServerState.Loaded(refused, Pairing.None)))
        assertTrue("settings that cannot be read", unattendedIn(ToolServerState.Loaded(null, Pairing.None)))
        assertTrue("settings not read yet", unattendedIn(ToolServerState.Loading))
    }

    @Test
    fun aPlanToListenHasTheSavedPortAndScreenshotsOnly() {
        val paired = Pairing.Paired(digestOf(TOKEN), generation = 1)
        for (screenshots in listOf(true, false)) {
            val saved =
                ToolServerSettings(enabled = true, port = 29_500, confirm = Confirm.REFUSE, screenshots = screenshots)
            val plan = planOf(ToolServerState.Loaded(saved, paired))
            val expected = ToolServerSettings(port = 29_500, screenshots = screenshots)
            assertEquals("screenshots $screenshots", ServerPlan.Listen(expected, paired), plan)
            val settings = (plan as ServerPlan.Listen).settings
            assertEquals(ToolServerConfig(port = 29_500), settings.server())
            assertEquals(ClientConfig(vision = screenshots), settings.client())
        }
    }
}

/** The connections served at once by default. */
private const val SERVED = 6

/** Closing a real server and starting the next can take longer on a loaded test machine. */
private const val REPLACEMENT_TIMEOUT_NS = 60_000_000_000L

/** Long enough for a server to have started anew, or a second serve to have listened, had it not waited. */
private const val SETTLE_MS = 300L
