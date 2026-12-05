package dev.phoneagent.app.setup

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Where [SubmitListener]'s callbacks run (its KDoc): [SubmitListener.paired] under the search's
 * lock once the stage is IDLE, and [SubmitListener.failed] under it too, so a search that ends
 * meanwhile comes wholly after the ask for the code again. A thread that takes the lock from inside
 * a callback has to wait for it (BLOCKED); one that gets through (TERMINATED) shows the callback
 * ran outside it. Each wait is bounded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SubmitListenerLockTest {
    private val config = SetupConfig(pairingSearchMs = 600_000L, pairingPortWaitMs = 5_000L)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val code = checkNotNull(PairingInput.code("482913"))
    private val note =
        object : PairingNote {
            override fun read(): PairingProblem? = null

            override fun write(problem: PairingProblem?) = Unit
        }
    private lateinit var search: PairingSearch
    private lateinit var pairing: Pairing

    /** A search that found [PORT] and runs on, and a pairing whose tries end with [outcome]. */
    private fun TestScope.set(
        outcome: PairingOutcome,
        renew: (Long) -> Unit = {},
        ended: () -> Unit = {},
    ) {
        search =
            PairingSearch(
                {
                    flow {
                        emit(PortChange.Announced(PORT))
                        awaitCancellation()
                    }
                },
                backgroundScope,
                config,
                { testScheduler.currentTime },
                renew,
            ) {
                pairing.searchEnded()
                ended()
            }
        pairing = Pairing({ _, _ -> outcome }, search, note, paired = {})
    }

    @Test(timeout = TIMEOUT_MS)
    fun `paired runs under the search's lock`() =
        runTest {
            set(PairingOutcome.PAIRED)
            pairing.start()
            runCurrent()
            val threads = mutableListOf<Thread>()
            val listener =
                object : SubmitListener {
                    override fun paired() {
                        threads += waiting(thread { search.whileSearching { } })
                    }
                }
            assertEquals(null, pairing.submit(code, PORT, listener = listener))
            threads.forEach { it.join(TIMEOUT_MS) }
            assertEquals(listOf(Thread.State.BLOCKED), states)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `paired comes once the stage is IDLE`() =
        runTest {
            set(PairingOutcome.PAIRED)
            pairing.start()
            runCurrent()
            val seen = mutableListOf<PairingStage>()
            val listener =
                object : SubmitListener {
                    override fun paired() {
                        seen += pairing.state.value.stage
                    }
                }
            assertEquals(null, pairing.submit(code, PORT, listener = listener))
            assertEquals(listOf(PairingStage.IDLE), seen)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a search that ends as a failed reply asks again comes after the ask and leaves nothing up`() =
        runTest {
            val notifier = PairingNotifier(context, config) { testScheduler.currentTime }
            set(PairingOutcome.WRONG_CODE, notifier::extendTo) { notifier.withdraw() }
            val stops = mutableListOf<Thread>()
            var stopOnAsk = false
            val notices =
                object : PairingNotices by notifier {
                    override fun ask(
                        problem: PairingProblem?,
                        invalid: Boolean,
                    ) {
                        if (stopOnAsk && problem == PairingProblem.WRONG_CODE) {
                            stopOnAsk = false
                            stops += waiting(thread { search.stop() })
                        }
                        notifier.ask(problem, invalid)
                    }
                }
            val flow = PairingFlow(pairing, notices, backgroundScope, 8_000L)
            flow.start()
            runCurrent()
            stopOnAsk = true
            flow.reply("482913") {}
            runCurrent()
            stops.single().join(TIMEOUT_MS)
            runCurrent()

            assertEquals(listOf(Thread.State.BLOCKED), states)
            assertEquals(
                listOf(false, PairingStage.IDLE, null, null),
                listOf(
                    search.searching,
                    pairing.state.value.stage,
                    shadowOf(manager).getNotification(NotificationIds.PAIRING),
                    replyIntent(),
                ),
            )
        }

    /** The states [waiting] saw, in order. */
    private val states = mutableListOf<Thread.State>()

    /** [running] once it waits for a lock or has ended, with that state added to [states]. */
    private fun waiting(running: Thread): Thread {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        while (running.state !in setOf(Thread.State.BLOCKED, Thread.State.TERMINATED)) {
            check(System.nanoTime() < deadline) { "the thread neither ended nor waited for a lock" }
            Thread.sleep(1)
        }
        states += running.state
        return running
    }

    /** The notification's reply intent, if it is still there. */
    private fun replyIntent(): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, PairingReplyReceiver::class.java),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE,
        )

    private companion object {
        const val PORT = 37_000
        const val TIMEOUT_MS = 30_000L
    }
}
