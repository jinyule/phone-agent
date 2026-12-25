@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The questions before a task starts: one asked at a time, answered once, by the options it offers. */
class StartQuestionsTest {
    private val onMain =
        StartAsk(
            StartTopic.MAIN_DISPLAY,
            listOf(StartOption.CONTINUE, StartOption.CANCEL),
            SurfaceUnavailableReason.API_TOO_OLD,
        )

    @Test
    fun aQuestionIsShownUntilItIsAnsweredOnceByAnOptionItOffers() =
        runTest {
            val questions = StartQuestions()
            val onlyContinue = StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE))
            val asked = async(start = CoroutineStart.UNDISPATCHED) { questions.ask(onlyContinue) }
            val shown = questions.current.value

            val notOffered = questions.answer(1, StartOption.CANCEL)
            val otherQuestion = questions.answer(2, StartOption.CONTINUE)
            val taken = questions.answer(1, StartOption.CONTINUE)
            val again = questions.answer(1, StartOption.CONTINUE)
            runCurrent()

            assertEquals(StartQuestion(1, onlyContinue), shown)
            assertEquals(listOf(false, false, true, false), listOf(notOffered, otherQuestion, taken, again))
            assertEquals(StartOption.CONTINUE, asked.await())
            assertNull("gone once answered", questions.current.value)
        }

    @Test
    fun eachQuestionHasItsOwnIdSoAnAnswerToAnEarlierOneIsNotTakenForIt() =
        runTest {
            val questions = StartQuestions()
            val first = async(start = CoroutineStart.UNDISPATCHED) { questions.ask(onMain) }
            questions.answer(1, StartOption.CONTINUE)
            first.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { questions.ask(onMain) }

            val late = questions.answer(1, StartOption.CANCEL)

            assertFalse(late)
            assertEquals(2L, questions.current.value?.id)
            assertTrue(questions.answer(2, StartOption.CANCEL))
            assertEquals(StartOption.CANCEL, second.await())
        }

    @Test
    fun aCancelledQuestionIsAnsweredCancelAndACancelBeforeAStartBeganDoesNotCount() =
        runTest {
            val questions = StartQuestions()
            questions.cancel()
            questions.begin()
            val asked = async(start = CoroutineStart.UNDISPATCHED) { questions.ask(onMain) }
            val shown = questions.current.value

            questions.cancel()

            assertEquals(onMain, shown?.ask)
            assertEquals(StartOption.CANCEL, asked.await())
            assertNull(questions.current.value)
        }

    @Test
    fun aStartCancelledBeforeItsQuestionAsksNothingAndGoesNoFurtherUntilTheNextBegins() =
        runTest {
            val questions = StartQuestions()
            questions.begin()

            questions.cancel()
            val asked = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { refused { questions.ask(onMain) } }
            val shown = questions.current.value
            val goesOn = refused { questions.ensureGoing() }
            questions.begin()
            val next = refused { questions.ensureGoing() }

            assertNull("nothing asked", shown)
            assertTrue("the question refused", asked.isCompleted && asked.await())
            assertTrue("the start goes no further", goesOn)
            assertFalse("the next start goes on", next)
        }

    /** Whether [block] was refused as a cancelled start. */
    private suspend fun refused(block: suspend () -> Unit): Boolean =
        try {
            block()
            false
        } catch (expected: StartCancelledException) {
            true
        }

    /** Every reason there is, each told on its own when it is not asked about. */
    @Test
    fun theMainDisplayIsAskedAboutOnlyForWantOfAnAgentDisplay() =
        runTest {
            val options = listOf(StartOption.CONTINUE, StartOption.CANCEL)
            val notAsked =
                SurfaceUnavailableReason.entries.filter { reason ->
                    val asked = MainDisplayCheck.question(SurfacePlan.Main(reason))
                    asked != StartAsk(StartTopic.MAIN_DISPLAY, options, reason)
                }

            assertEquals("not asked before the main display", emptyList<SurfaceUnavailableReason>(), notAsked)
            assertNull("the user's own choice", MainDisplayCheck.question(SurfacePlan.Main(reason = null)))
            assertEquals(StartOutcome.GO, MainDisplayCheck.answered(StartOption.CONTINUE))
            assertEquals(StartOutcome.CANCEL, MainDisplayCheck.answered(StartOption.CANCEL))
        }
}
