package dev.phoneagent.app.setup

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBroadcastPendingResult
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit

/**
 * A code replied to the pairing notification, through the receiver, the real flow, search and
 * notifier, to a fake client, on the main looper: in a process started for the reply, so no search
 * ran before it.
 */
@RunWith(AndroidJUnit4::class)
class PairingReplyReceiverTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val config = SetupConfig()
    private val asked = mutableListOf<String>()
    private var answer: suspend () -> PairingOutcome = { PairingOutcome.PAIRED }
    private var launches = 0

    private val flow: PairingFlow by lazy {
        val notifier = PairingNotifier(context, config)
        lateinit var pairing: Pairing
        // The dialog announces its port for as long as discovery runs.
        val ports = {
            flow {
                emit(PortChange.Announced(PORT))
                awaitCancellation()
            }
        }
        val search =
            PairingSearch(ports, scope, config, SystemClock::elapsedRealtime, notifier::extendTo) {
                pairing.searchEnded()
                notifier.withdraw()
            }
        val note =
            object : PairingNote {
                override fun read(): PairingProblem? = null

                override fun write(problem: PairingProblem?) = Unit
            }
        val client =
            PairingClient { port, code ->
                asked += "$port ${code.digits}"
                answer()
            }
        pairing = Pairing(client, search, note, paired = { launches++ })
        PairingFlow(pairing, notifier, scope, config.replyBudgetMs)
    }

    private val receiver = PairingReplyReceiver { flow }

    @Before
    fun register() {
        ShadowLog.clear()
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    @After
    fun unregister() {
        context.unregisterReceiver(receiver)
        scope.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun reply(typed: CharSequence) {
        val intent = Intent(ACTION).setPackage(context.packageName)
        val results = Bundle().apply { putCharSequence(PairingNotifier.KEY, typed) }
        RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(PairingNotifier.KEY).build()), intent, results)
        context.sendBroadcast(intent)
        idle()
    }

    private fun shownTitle(): String? =
        shadowOf(manager)
            .getNotification(NotificationIds.PAIRING)
            ?.extras
            ?.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()

    private fun finished(): Boolean {
        val pending: BroadcastReceiver.PendingResult = shadowOf(receiver).originalPendingResult
        return Shadow.extract<ShadowBroadcastPendingResult>(pending).future.isDone
    }

    @Test
    fun `a code replied pairs at the port the search finds, and the receiver is let go`() {
        reply(" 482 913 ")
        assertEquals(listOf("$PORT 482913"), asked)
        assertEquals(context.getString(R.string.pairing_paired), shownTitle())
        assertEquals(1, launches)
        assertTrue(shadowOf(receiver).wentAsync())
        assertTrue(finished())
    }

    @Test
    fun `the receiver holds the broadcast until the pairing ended`() {
        val outcome = CompletableDeferred<PairingOutcome>()
        answer = { outcome.await() }
        reply("482913")
        assertEquals("pairing", listOf("$PORT 482913"), asked)
        assertFalse("held while it pairs", finished())
        outcome.complete(PairingOutcome.PAIRED)
        idle()
        assertEquals(context.getString(R.string.pairing_paired), shownTitle())
        assertTrue(finished())
    }

    @Test
    fun `a pairing that does not end lets the receiver go once the reply's time is up`() {
        answer = { CompletableDeferred<PairingOutcome>().await() }
        reply("482913")
        shadowOf(Looper.getMainLooper()).idleFor(config.replyBudgetMs - 1, TimeUnit.MILLISECONDS)
        assertFalse("held until then", finished())
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
        assertTrue(finished())
        assertEquals("still pairing", context.getString(R.string.pairing_in_progress), shownTitle())
    }

    @Test
    fun `a code that does not pair asks again with why`() {
        answer = { PairingOutcome.WRONG_CODE }
        reply("482913")
        val shown = checkNotNull(shadowOf(manager).getNotification(NotificationIds.PAIRING))
        assertEquals(
            context.getString(R.string.pairing_ask_title),
            shown.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            context.getString(R.string.setup_issue_pairing_wrong_code),
            shown.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(0, launches)
        assertTrue(finished())
    }

    @Test
    fun `what is no code is not paired with and asked for again`() {
        reply("48291")
        assertEquals(emptyList<String>(), asked)
        val shown = checkNotNull(shadowOf(manager).getNotification(NotificationIds.PAIRING))
        assertEquals(
            context.getString(R.string.setup_issue_pairing_code_invalid),
            shown.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertTrue(finished())
    }

    @Test
    fun `a broadcast without the reply does nothing`() {
        context.sendBroadcast(Intent(ACTION).setPackage(context.packageName))
        idle()
        assertFalse(shadowOf(receiver).wentAsync())
        assertEquals(emptyList<String>(), asked)
        assertEquals(0, shadowOf(manager).size())
    }

    @Test
    fun `no part of the code reaches the log, whatever the outcome`() {
        val typed = listOf("482913", " 482 913 ", "482-913", "48291")
        val answers =
            PairingOutcome.entries.map { outcome -> outcome.name to { outcome } } +
                ("throws" to { throw IllegalStateException("the code 482913 did not pair") })
        val rows =
            answers.flatMap { (name, outcome) ->
                typed.map { code ->
                    answer = { outcome() }
                    reply(code)
                    Triple("$name '$code'", leaks(), emptyList<String>())
                }
            }
        assertRows(rows)
        assertEquals("every code was paired with", answers.size * 3, asked.size)
        assertTrue("the throwing client was logged", ShadowLog.getLogs().any { "IllegalStateException" in it.msg })
    }

    @Test
    fun `the receiver is declared, and not exported`() {
        val component = ComponentName(context, PairingReplyReceiver::class.java)

        @Suppress("DEPRECATION") // Robolectric 4.17 implements the int-flags overload only.
        val info = context.packageManager.getReceiverInfo(component, 0)
        assertFalse(info.exported)
    }

    /** Log lines holding the code's digits, or the digits as typed. */
    private fun leaks(): List<String> =
        ShadowLog
            .getLogs()
            .map { "${it.tag} ${it.msg} ${it.throwable}" }
            .filter { line -> listOf("482913", "482 913", "482-913", "48291").any { it in line } }

    private companion object {
        const val ACTION = "dev.phoneagent.test.PAIRING_REPLY"
        const val PORT = 40_001
    }
}
