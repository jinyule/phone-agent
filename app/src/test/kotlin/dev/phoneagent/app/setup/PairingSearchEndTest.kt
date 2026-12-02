package dev.phoneagent.app.setup

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/**
 * Around the end of a search, with the notification as the system gets it: once a search ended,
 * nothing asks for the code and no reply can be sent, until the user starts one again; the user's
 * "pair" comes wholly before a pairing's end or wholly after it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class PairingSearchEndTest {
    private val config = SetupConfig(pairingSearchMs = WINDOW_MS, pairingPortWaitMs = WAIT_MS)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val code = checkNotNull(PairingInput.code("482913"))

    /** What the client answers. */
    private var answer: suspend () -> PairingOutcome = { PairingOutcome.WRONG_CODE }

    /** Ends the discovery of every search: each announces [PORT], then waits for this. */
    private val discoveryEnds = CompletableDeferred<Unit>()

    /** Runs as the pairing writes its note, with what it writes. */
    private var onNoteWrite: (PairingProblem?) -> Unit = {}

    /** Runs as a pairing succeeded, after its end. */
    private var onPaired: () -> Unit = {}

    /** Runs as the pairing is about to write a stage, under the search's lock. */
    private var onStageWrite: () -> Unit = {}

    /** Runs as the search ends, under its lock, before the pairing hears of it. */
    private var onSearchEnd: () -> Unit = {}

    /** Runs as the flow asks again, before the notifier does. */
    private var onAskAgain: () -> Unit = {}

    /** Set, the next read of the search's clock stops the search first. */
    private var stopOnClock = false

    private lateinit var notifier: PairingNotifier
    private lateinit var pairing: Pairing
    private lateinit var search: PairingSearch

    private fun TestScope.flow(): PairingFlow {
        notifier = PairingNotifier(context, config) { testScheduler.currentTime }
        val clock = {
            if (stopOnClock) {
                stopOnClock = false
                search.stop()
            }
            testScheduler.currentTime
        }
        search =
            PairingSearch(
                {
                    flow {
                        emit(PortChange.Announced(PORT))
                        discoveryEnds.await()
                    }
                },
                backgroundScope,
                config,
                clock,
                notifier::extendTo,
            ) {
                onSearchEnd()
                pairing.searchEnded()
                notifier.withdraw()
            }
        val note =
            object : PairingNote {
                override fun read(): PairingProblem? = null

                override fun write(problem: PairingProblem?) = onNoteWrite(problem)
            }
        pairing = Pairing({ _, _ -> answer() }, search, note, paired = { onPaired() }) { onStageWrite() }
        val notices =
            object : PairingNotices by notifier {
                override fun askAgain(problem: PairingProblem?) {
                    onAskAgain()
                    notifier.askAgain(problem)
                }
            }
        return PairingFlow(pairing, notices, backgroundScope, BUDGET_MS)
    }

    private fun displayed(): Notification? = shadowOf(manager).getNotification(NotificationIds.PAIRING)

    /** The reply's PendingIntent as the system keeps it; `null` once taken back, or before an ask made one. */
    private fun reply(): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, PairingReplyReceiver::class.java),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE,
        )

    /** Nothing searched for, nothing under way, nothing up in the notification and no reply to send. */
    private val over = listOf(false, PairingStage.IDLE, null, null)

    private fun observed(): List<Any?> = listOf(search.searching, pairing.state.value.stage, displayed(), reply())

    @Test(timeout = TIMEOUT_MS)
    fun `a code asked for again as the search ends goes with it`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            // Swiped away: back at the pairing step, it is asked for again.
            manager.cancel(NotificationIds.PAIRING)
            val stops = mutableListOf<Thread>()
            onAskAgain = {
                onAskAgain = {}
                // The search's end, on the thread of its discovery or its deadline.
                stops += stopping()
            }
            flow.touch()
            runCurrent()
            stops.single().join(TIMEOUT_MS)
            runCurrent()
            assertEquals(over, observed())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `back at the pairing step as the search ends, none is started`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            stopOnClock = true
            flow.touch()
            runCurrent()
            assertEquals(over, observed())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply that does not pair once its search ended asks for nothing, and the page says why`() =
        runTest {
            val answered = CompletableDeferred<PairingOutcome>()
            answer = { answered.await() }
            val flow = flow()
            flow.start()
            runCurrent()
            var done = 0
            flow.reply(code.digits) { done++ }
            runCurrent()
            discoveryEnds.complete(Unit)
            runCurrent()
            answered.complete(PairingOutcome.WRONG_CODE)
            runCurrent()
            assertEquals(over, observed())
            assertEquals(PairingProblem.WRONG_CODE, pairing.state.value.problem)
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply that is no code once its search ended posts nothing`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            search.stop()
            var done = 0
            flow.reply("48291") { done++ }
            runCurrent()
            assertEquals(over, observed())
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code replied once its search ended searches again, and asks again with why it did not pair`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            search.stop()
            flow.reply(code.digits) {}
            runCurrent()
            val asked = checkNotNull(displayed())
            assertEquals(
                listOf(true, PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE)),
                listOf(search.searching, pairing.state.value),
            )
            val why = asked.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            assertEquals(context.getString(R.string.setup_issue_pairing_wrong_code), why)
            assertEquals(false, shadowOf(asked.actions.single().actionIntent).isCanceled)
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pair tapped as a pairing ends comes before its end, which takes back what it asked`() =
        runTest {
            answer = { PairingOutcome.PAIRED }
            flow().start()
            runCurrent()
            var taps = 0
            onNoteWrite = { problem ->
                // As the pairing forgets the last problem, before its end; "pair" runs on another IO thread.
                if (problem == null && pairing.state.value.stage == PairingStage.PAIRING && taps == 0) {
                    taps++
                    pairing.start { notifier.ask(problem = null, invalid = false) }
                }
            }
            assertEquals(null, pairing.submit(code, PORT))
            assertEquals(1, taps)
            assertEquals(over, observed())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pair tapped once a pairing ended starts a new search, which asks for the code`() =
        runTest {
            answer = { PairingOutcome.PAIRED }
            flow().start()
            runCurrent()
            onPaired = { pairing.start { notifier.ask(problem = null, invalid = false) } }
            assertEquals(null, pairing.submit(code, PORT))
            assertEquals(listOf(true, PairingStage.SEARCHING), listOf(search.searching, pairing.state.value.stage))
            assertEquals(false, shadowOf(checkNotNull(displayed()).actions.single().actionIntent).isCanceled)
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pair tapped as a pairing writes its end waits for it, and asks in a search of its own`() =
        runTest {
            answer = { PairingOutcome.PAIRED }
            flow().start()
            runCurrent()
            val taps = mutableListOf<Thread>()
            onStageWrite = {
                onStageWrite = {}
                // "Pair" on another IO thread, as the pairing stopped the search and has not written IDLE.
                taps += waited(thread { pairing.start { notifier.ask(problem = null, invalid = false) } })
            }
            assertEquals(null, pairing.submit(code, PORT))
            taps.single().join(TIMEOUT_MS)
            runCurrent()
            assertEquals(listOf(true, PairingStage.SEARCHING), listOf(search.searching, pairing.state.value.stage))
            assertEquals(false, shadowOf(checkNotNull(displayed()).actions.single().actionIntent).isCanceled)
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pair tapped as a replied code's pairing writes its end asks after the paired notice`() =
        runTest {
            answer = { PairingOutcome.PAIRED }
            val flow = flow()
            flow.start()
            runCurrent()
            val taps = mutableListOf<Thread>()
            onStageWrite = {
                onStageWrite = {}
                // "Pair" on another IO thread, as the pairing stopped the search and has not written IDLE.
                taps += waited(thread { pairing.start { notifier.ask(problem = null, invalid = false) } })
            }
            // The tap's search asked before the pairing's caller goes on.
            onPaired = { taps.single().join(TIMEOUT_MS) }

            flow.reply(code.digits) {}
            runCurrent()

            assertEquals(
                listOf(true, PairingStage.SEARCHING, context.getString(R.string.pairing_ask_title), false),
                listOf(search.searching, pairing.state.value.stage, title(), reply()?.let { shadowOf(it).isCanceled }),
            )
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a replied code that fails asks again before a code typed in the app meanwhile takes its turn`() =
        runTest {
            val answers = ArrayDeque(List(2) { CompletableDeferred<PairingOutcome>() })
            val (replied, typed) = answers.toList()
            answer = { answers.removeFirst().await() }
            val flow = flow()
            flow.start()
            runCurrent()
            flow.reply(code.digits) {}
            runCurrent()
            // The app's submit on a thread that runs it once it may, before the reply's coroutine goes on.
            val app = CoroutineScope(Executor(Runnable::run).asCoroutineDispatcher())
            app.launch { pairing.submit(code, PORT) }

            replied.complete(PairingOutcome.UNREACHABLE)
            runCurrent()
            val whileTyped = listOf(pairing.state.value.stage, title(), displayed()?.actions?.size)
            typed.complete(PairingOutcome.UNREACHABLE)
            runCurrent()
            val afterBoth = listOf(search.searching, pairing.state.value.stage, title(), displayed()?.actions?.size)

            val asking = listOf(context.getString(R.string.pairing_ask_title), 1)
            assertEquals(
                listOf(listOf(PairingStage.PAIRING) + asking, listOf(true, PairingStage.SEARCHING) + asking),
                listOf(whileTyped, afterBoth),
            )
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a late reply another pairing came before leaves the next search's ask to go on as the search does`() =
        runTest {
            var tries = 0
            answer = {
                tries++
                PairingOutcome.PAIRED
            }
            val flow = flow()
            flow.start()
            runCurrent()
            val scheduled = ArrayDeque<Runnable>()
            val later =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        scheduled.addLast(block)
                    }
                }
            // Replied to the first search's ask; its coroutine runs once a code typed in the app paired and
            // a new search asks.
            PairingFlow(pairing, notifier, CoroutineScope(later), BUDGET_MS).reply(code.digits) {}
            assertEquals(null, pairing.submit(code, PORT))
            flow.start()
            runCurrent()
            repeat(LATE_STEPS) { scheduled.removeFirstOrNull()?.run() }
            check(scheduled.isEmpty()) { "work left on the late reply" }
            val asked = displayed()

            advanceTimeBy(WINDOW_MS / 2)
            flow.touch()
            runCurrent()

            assertEquals(
                listOf(1, true, context.getString(R.string.pairing_ask_title), true, WINDOW_MS),
                listOf(tries, search.searching, title(), displayed() !== asked, displayed()?.timeoutAfter),
            )
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pair tapped as a pairing's end stops the search waits until the stage is IDLE, and searches anew`() =
        runTest {
            answer = { PairingOutcome.PAIRED }
            flow().start()
            runCurrent()
            val taps = mutableListOf<Thread>()
            val seenByTap = mutableListOf<PairingStage>()
            onSearchEnd = {
                onSearchEnd = {}
                // "Pair" on another IO thread, as the search stops; the stage it finds once it may go on.
                onNoteWrite = { seenByTap += pairing.state.value.stage }
                taps += waited(thread { pairing.start { notifier.ask(problem = null, invalid = false) } })
            }
            val tapAsIdleIsWritten = mutableListOf<Thread.State>()
            onStageWrite = {
                if (tapAsIdleIsWritten.isEmpty()) tapAsIdleIsWritten += taps.single().state
            }

            assertEquals(null, pairing.submit(code, PORT))
            taps.single().join(TIMEOUT_MS)
            runCurrent()

            assertEquals(
                listOf(listOf(Thread.State.BLOCKED), listOf(PairingStage.IDLE), true, PairingStage.SEARCHING),
                listOf(tapAsIdleIsWritten, seenByTap, search.searching, pairing.state.value.stage),
            )
            search.stop()
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a reader of the search as a pairing ends it finds the end and the stage IDLE together`() =
        runTest {
            answer = { PairingOutcome.PAIRED }
            flow().start()
            runCurrent()
            val readers = mutableListOf<Thread>()
            val read = mutableListOf<Pair<Boolean, PairingStage>>()
            onStageWrite = {
                onStageWrite = {}
                // Another thread reads the search and the stage, as the pairing ended the search and writes IDLE.
                val reader = thread { search.whileSearching { on -> read += on to pairing.state.value.stage } }
                readers += waited(reader)
            }

            assertEquals(null, pairing.submit(code, PORT))
            readers.single().join(TIMEOUT_MS)

            assertEquals(listOf(false to PairingStage.IDLE), read)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code sent as a pairing writes its end counts from after that pairing, and is tried`() =
        runTest {
            var tries = 0
            answer = {
                tries++
                PairingOutcome.PAIRED
            }
            val flow = flow()
            flow.start()
            runCurrent()
            val taken = mutableListOf<Int>()
            onStageWrite = {
                if (taken.isEmpty() && pairing.state.value.stage == PairingStage.PAIRING) {
                    taken += pairing.pairings
                    flow.submit(code, PORT)
                }
            }

            assertEquals(null, pairing.submit(code, PORT))
            runCurrent()

            assertEquals(listOf(listOf(1), 2, 2), listOf(taken, tries, pairing.pairings))
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply that is not tried leaves nothing up, as the search's end takes its notification back`() =
        runTest {
            val typed = CompletableDeferred<PairingOutcome>()
            var tries = 0
            answer = {
                tries++
                typed.await()
            }
            val flow = flow()
            flow.start()
            runCurrent()
            val sent = checkNotNull(reply())
            flow.submit(code, PORT)
            runCurrent()
            var done = 0
            // The reply's work runs, and posts that a reply was sent, while the code typed in the app pairs.
            flow.reply(code.digits) { done++ }
            runCurrent()

            typed.complete(PairingOutcome.PAIRED)
            runCurrent()

            assertEquals(
                listOf(null, true, PairingStage.IDLE, 1, 1),
                listOf(displayed(), shadowOf(sent).isCanceled, pairing.state.value.stage, tries, done),
            )
        }

    @Test(timeout = TIMEOUT_MS)
    fun `back at the pairing step half way, the ask is posted again to go with the longer search`() =
        runTest {
            val flow = flow()
            flow.start()
            runCurrent()
            val asked = displayed()

            advanceTimeBy(WINDOW_MS / 2)
            flow.touch()
            runCurrent()

            assertEquals(
                listOf(true, true, WINDOW_MS),
                listOf(search.searching, displayed() !== asked, displayed()?.timeoutAfter),
            )
            search.stop()
        }

    private fun title(): String? = displayed()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    /** A stop of [search] on another thread, once it ended or waits for a lock. */
    private fun stopping(): Thread = waited(thread { search.stop() })

    /** [running], once it ended or waits for a lock. */
    private fun waited(running: Thread): Thread {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        while (running.state !in setOf(Thread.State.BLOCKED, Thread.State.TERMINATED)) {
            check(System.nanoTime() < deadline) { "the thread neither ended nor waited for a lock" }
            Thread.sleep(1)
        }
        return running
    }

    private companion object {
        const val PORT = 37_000
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
        const val BUDGET_MS = 8_000L
        const val LATE_STEPS = 8
    }
}
