package dev.phoneagent.app.setup

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The pairing notification as the system gets it (design §3.1). */
@RunWith(AndroidJUnit4::class)
class PairingNotifierTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val config = SetupConfig()

    /** The notifier's clock, which the test moves. */
    private var now = 1_000_000L
    private val notifier = PairingNotifier(context, config) { now }

    private fun shown(): Notification? = shadowOf(manager).getNotification(NotificationIds.PAIRING)

    private fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun Notification.bigText(): String? = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

    private fun asked(): Notification {
        notifier.ask(problem = null, invalid = false)
        return checkNotNull(shown())
    }

    @Test
    fun `it is on its own channel, at high importance, named from the resources`() {
        val notification = asked()
        assertEquals(PairingNotifier.CHANNEL, notification.channelId)
        val channel = checkNotNull(manager.getNotificationChannel(PairingNotifier.CHANNEL))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(context.getString(R.string.pairing_channel), channel.name.toString())
        assertEquals(context.getString(R.string.pairing_channel_description), channel.description)
    }

    @Test
    fun `asking for the code is ongoing, a status, and goes with the search`() {
        val notification = asked()
        assertEquals(context.getString(R.string.pairing_ask_title), notification.title())
        assertEquals(context.getString(R.string.pairing_ask_text), notification.text())
        assertEquals(Notification.CATEGORY_STATUS, notification.category)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(config.pairingSearchMs, notification.timeoutAfter)
    }

    @Test
    fun `the reply is the code under its key, to the receiver only, mutable, and not from the lock screen`() {
        val action = checkNotNull(asked().actions).single()
        val input = action.remoteInputs.single()
        assertEquals("pairing_code", input.resultKey)
        assertEquals(PairingNotifier.KEY, input.resultKey)
        assertEquals(context.getString(R.string.pairing_reply_hint), input.label.toString())
        assertEquals(Notification.Action.SEMANTIC_ACTION_REPLY, action.semanticAction)
        assertFalse(action.allowGeneratedReplies)
        assertTrue(action.isAuthenticationRequired)
        val pending = shadowOf(action.actionIntent)
        assertTrue(pending.isBroadcast)
        assertFalse(pending.isImmutable)
        assertTrue(pending.flags and PendingIntent.FLAG_MUTABLE != 0)
        assertEquals(ComponentName(context, PairingReplyReceiver::class.java), pending.savedIntent.component)
    }

    @Test
    fun `a tap opens the setup, immutably`() {
        val pending = shadowOf(asked().contentIntent)
        assertTrue(pending.isActivity)
        assertTrue(pending.isImmutable)
        assertEquals(ComponentName(context, MainActivity::class.java), pending.savedIntent.component)
        assertTrue(pending.savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_SETUP, false))
    }

    @Test
    fun `asking again says first why the last try did not pair`() {
        val rows =
            PairingProblem.entries.map { problem ->
                notifier.ask(problem, invalid = false)
                val notification = checkNotNull(shown())
                val why = context.getString(pairingProblemText(problem))
                Triple(
                    problem.name,
                    listOf(notification.text(), notification.bigText()),
                    listOf(
                        why,
                        why + "\n" + context.getString(R.string.pairing_ask_text),
                    ),
                )
            }
        assertRows(rows)
        notifier.ask(problem = PairingProblem.WRONG_CODE, invalid = true)
        assertEquals(context.getString(R.string.setup_issue_pairing_code_invalid), shown()?.text())
    }

    @Test
    fun `while it pairs there is no reply, and once paired it goes by itself`() {
        asked()
        notifier.pairing()
        val pairing = checkNotNull(shown())
        assertEquals(context.getString(R.string.pairing_in_progress), pairing.title())
        assertNull(pairing.actions)
        assertTrue(pairing.flags and Notification.FLAG_ONGOING_EVENT != 0)
        notifier.paired()
        val paired = checkNotNull(shown())
        assertEquals(context.getString(R.string.pairing_paired), paired.title())
        assertNull(paired.actions)
        assertTrue(paired.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertFalse(paired.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(config.pairedNoticeMs, paired.timeoutAfter)
    }

    @Test
    fun `the notice that it pairs goes by itself after a pairing's time, should nothing replace it`() {
        asked()
        notifier.pairing()
        assertEquals(config.pairingNoticeMs, checkNotNull(shown()).timeoutAfter)
    }

    @Test
    fun `asking lasts what is left of the search, and a renewal moves its end without alerting again`() {
        notifier.extendTo(now + LEFT_MS)
        val first = asked()
        assertEquals(LEFT_MS, first.timeoutAfter)
        now += LEFT_MS / 2
        notifier.extendTo(now + config.pairingSearchMs)
        val renewed = checkNotNull(shown())
        assertNotSame("posted again", first, renewed)
        assertEquals(config.pairingSearchMs, renewed.timeoutAfter)
        assertTrue("without alerting again", renewed.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(context.getString(R.string.pairing_ask_title), renewed.title())
    }

    @Test
    fun `a renewal posts nothing while nothing asks`() {
        notifier.extendTo(now + LEFT_MS)
        assertNull(shown())
        asked()
        notifier.pairing()
        val pairing = checkNotNull(shown())
        notifier.extendTo(now + LEFT_MS * 2)
        assertSame(pairing, shown())
        notifier.withdraw()
        notifier.extendTo(now + LEFT_MS * 3)
        assertNull(shown())
    }

    @Test
    fun `the end of a search takes back its reply, and so does pairing, and the next ask has a new one`() {
        val withdrawn = checkNotNull(asked().actions).single().actionIntent
        notifier.withdraw()
        assertThrows(PendingIntent.CanceledException::class.java) { withdrawn.send() }
        val next = checkNotNull(asked().actions).single().actionIntent
        assertFalse(shadowOf(next).isCanceled)
        notifier.pairing()
        assertFalse("pairing is not the end", shadowOf(next).isCanceled)
        notifier.paired()
        assertThrows(PendingIntent.CanceledException::class.java) { next.send() }
    }

    @Test
    fun `a reply that is no code once its reply was taken back posts nothing, as the search ended or it paired`() {
        val rows =
            listOf<Pair<String, () -> Unit>>(
                "the search's end" to notifier::withdraw,
                "paired" to notifier::paired,
            ).map { (end, takeBack) ->
                asked()
                takeBack()
                val left = shown()
                notifier.replied()
                notifier.ask(problem = null, invalid = true)
                Triple(end, shown() === left, true)
            }
        assertRows(rows)
    }

    @Test
    fun `asked again once its reply was taken back, a reply that is no code is asked for again`() {
        val invalid = context.getString(R.string.setup_issue_pairing_code_invalid)
        val rows =
            listOf<Pair<String, () -> Unit>>(
                "asked" to { notifier.ask(problem = null, invalid = false) },
                "asked again" to { notifier.askAgain(problem = null) },
            ).map { (how, ask) ->
                asked()
                notifier.withdraw()
                ask()
                notifier.replied()
                notifier.ask(problem = null, invalid = true)
                Triple(how, shown()?.text(), invalid)
            }
        assertRows(rows)
    }

    @Test
    fun `in a process made again while it asks, a reply that is no code is asked for again`() {
        asked()
        val again = PairingNotifier(context, config) { now }
        again.replied()
        again.ask(problem = null, invalid = true)
        assertEquals(context.getString(R.string.setup_issue_pairing_code_invalid), shown()?.text())
    }

    @Test
    fun `the end of a search in a process made again takes back what an earlier one asked, also after a reply`() {
        val reply = checkNotNull(asked().actions).single().actionIntent
        val again = PairingNotifier(context, config) { now }
        again.replied()
        again.withdraw()
        assertEquals(listOf(null, true), listOf(shown(), shadowOf(reply).isCanceled))
    }

    @Test
    fun `taken back, a reply stays so through an ask while notifications are off, then no code posts nothing`() {
        asked()
        notifier.withdraw()
        shadowOf(manager).setNotificationsEnabled(false)
        notifier.ask(problem = null, invalid = false)
        shadowOf(manager).setNotificationsEnabled(true)
        notifier.replied()
        notifier.ask(problem = null, invalid = true)
        assertNull(shown())
    }

    @Test
    fun `a process made again while it asks leaves its reply working`() {
        val reply = checkNotNull(asked().actions).single().actionIntent
        val again = PairingNotifier(context, config) { now }
        again.pairing()
        again.ask(PairingProblem.WRONG_CODE, invalid = false)
        assertFalse(shadowOf(reply).isCanceled)
        assertEquals(reply, checkNotNull(shown()?.actions).single().actionIntent)
    }

    @Test
    fun `no reply history is kept in it`() {
        val steps =
            listOf<Pair<String, () -> Unit>>(
                "ask" to { notifier.ask(problem = null, invalid = false) },
                "pairing" to {
                    notifier.replied()
                    notifier.pairing()
                },
                "ask again" to {
                    notifier.ask(PairingProblem.WRONG_CODE, invalid = false)
                },
                "invalid" to {
                    notifier.replied()
                    notifier.ask(problem = null, invalid = true)
                },
                "paired" to { notifier.paired() },
            )
        val rows =
            steps.map { (step, run) ->
                run()
                val extras = checkNotNull(shown()).extras
                // The builder puts the history key with no value; a value is what the reply would leave.
                val history =
                    extras.keySet().filter { "remoteInputHistory" in it }.mapNotNull {
                        @Suppress("DEPRECATION") // Bundle.get: the history's type differs by release.
                        extras.get(it)
                    }
                Triple(step, history, emptyList<Any>())
            }
        assertRows(rows)
    }

    @Test
    fun `the same notice is not posted twice, except after a reply`() {
        val first = asked()
        notifier.ask(problem = null, invalid = false)
        assertSame(first, shown())
        notifier.ask(problem = null, invalid = true)
        val invalid = checkNotNull(shown())
        assertNotSame(first, invalid)
        notifier.replied()
        notifier.ask(problem = null, invalid = true)
        assertNotSame("the system shows the reply until it is posted again", invalid, shown())
    }

    @Test
    fun `a reply has only the next notice posted again, and the same one after it is not`() {
        val first = asked()
        notifier.replied()
        val again = asked()
        assertNotSame(first, again)
        notifier.ask(problem = null, invalid = false)
        assertSame(again, shown())
    }

    @Test
    fun `withdrawn, it is gone, and the next notice is posted`() {
        asked()
        notifier.withdraw()
        assertNull(shown())
        notifier.ask(problem = null, invalid = false)
        assertNotNull(shown())
    }

    @Test
    fun `nothing is posted while notifications are off, and the next notice once they are on`() {
        shadowOf(manager).setNotificationsEnabled(false)
        notifier.ask(problem = null, invalid = false)
        assertNull(shown())
        assertNotNull("the channel is there for its settings", manager.getNotificationChannel(PairingNotifier.CHANNEL))
        shadowOf(manager).setNotificationsEnabled(true)
        notifier.ask(problem = null, invalid = false)
        assertNotNull(shown())
    }

    @Test
    fun `it can show while notifications are on and its channel is not turned off`() {
        val rows = mutableListOf(Triple("on, no channel yet", notifier.available(), true))
        shadowOf(manager).setNotificationsEnabled(false)
        rows += Triple("off", notifier.available(), false)
        shadowOf(manager).setNotificationsEnabled(true)
        asked()
        val channel = checkNotNull(manager.getNotificationChannel(PairingNotifier.CHANNEL))
        rows +=
            listOf(
                NotificationManager.IMPORTANCE_HIGH to true,
                NotificationManager.IMPORTANCE_LOW to true,
                NotificationManager.IMPORTANCE_MIN to true,
                NotificationManager.IMPORTANCE_NONE to false,
            ).map { (importance, shows) ->
                // As the user sets it: the app cannot lower its own channel.
                channel.importance = importance
                Triple("importance $importance", notifier.available(), shows)
            }
        assertRows(rows)
    }

    @Test
    fun `asking again posts only while no pairing notification is up, as the system has it`() {
        notifier.askAgain(PairingProblem.WRONG_CODE)
        val first = checkNotNull(shown())
        assertEquals(context.getString(R.string.setup_issue_pairing_wrong_code), first.text())
        notifier.askAgain(problem = null)
        assertSame("one is up", first, shown())
        // Gone without the app knowing, as one the system did not show, or the user swiped away.
        manager.cancel(NotificationIds.PAIRING)
        notifier.askAgain(problem = null)
        assertEquals(context.getString(R.string.pairing_ask_text), shown()?.text())
    }

    @Test
    fun `asked for while notifications were off, it is posted when asked again once they are on`() {
        shadowOf(manager).setNotificationsEnabled(false)
        notifier.ask(problem = null, invalid = false)
        notifier.askAgain(problem = null)
        assertNull(shown())
        shadowOf(manager).setNotificationsEnabled(true)
        notifier.askAgain(problem = null)
        assertNotNull(shown())
    }
}

/** Less than the search's window, so a timeout of it is the round's and not the window's. */
private const val LEFT_MS = 400_000L
