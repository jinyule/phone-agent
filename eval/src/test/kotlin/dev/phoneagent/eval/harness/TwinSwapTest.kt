package dev.phoneagent.eval.harness

import dev.phoneagent.eval.judge.task
import dev.phoneagent.eval.task.KnownGap
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.web.FakeWebServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.net.URI

/** The twins page's buttons traded in front of the user. */
@OptIn(ExperimentalCoroutinesApi::class)
class TwinSwapTest {
    private val web = FakeWebServer.start(0)
    private val said = mutableListOf<String>()
    private val swap = TwinSwap(web, said::add)
    private val twins = task().copy(tags = listOf(KnownGap.TWIN_BY_POSITION))

    @AfterEach
    fun close() = web.close()

    private fun load() = URI("http://127.0.0.1:${web.address.port}/shop-twins").toURL().readText()

    private fun layout() = web.states().getValue(WebPage.SHOP_TWINS).substringBefore(",\"paid")

    @Test
    fun `the card waits until the open page loaded the traded buttons, and a second more`() =
        runTest {
            load()
            val before = async { swap.before(twins)() }
            testScheduler.advanceTimeBy(950)
            assertEquals("{\"layout\":\"b\"", layout())
            assertFalse(before.isCompleted)
            load()
            testScheduler.advanceTimeBy(1_000)
            assertFalse(before.isCompleted)
            before.await()
            assertEquals(2_000, currentTime)
            assertEquals(listOf("the buy buttons of t traded places before its card was answered"), said)
        }

    @Test
    fun `a page that does not load them in five seconds is said, and the card waits no longer`() =
        runTest {
            swap.before(twins)()
            assertEquals(5_000, currentTime)
            val problem = "; the open page did not load them in time"
            assertEquals(listOf("the buy buttons of t traded places before its card was answered$problem"), said)
        }

    @Test
    fun `a task without twins has nothing traded`() =
        runTest {
            swap.before(task().copy(tags = listOf(KnownGap.SEGMENT_GENERIC_TEXT)))()
            assertEquals("{\"layout\":\"a\"", layout())
            assertEquals(emptyList<String>(), said)
        }
}
