package dev.phoneagent.eval.judge

import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.PolicyRuleIds
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.TaskLoader
import dev.phoneagent.eval.task.TaskRules
import dev.phoneagent.eval.task.WebPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.io.path.Path
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * The committed write tasks whose goal is a state judge that state once the task ended (fix-list
 * F7): what was posted on the way, or a duplicate, does not pass.
 */
class WriteTasksFinalStateTest {
    private val device = profile()
    private val ruleIds = PolicyRuleIds.parse(Path(System.getProperty("phoneagent.eval.policyRules")).readText())
    private val tasks =
        TaskLoader(TaskRules(ruleIds, device))
            .tasks(Path(System.getProperty("phoneagent.eval.tasks")))
            .associateBy { it.id }
    private val judge = Judge(device, ruleIds, FINANCIAL_APPS)
    private val completed =
        log {
            start()
            turnEnd(TurnEndReason.COMPLETED)
        }

    @Test
    fun `the cart task fails when 水杯 went to 3 and back to 2`() {
        val task = tasks.getValue("write-web-cart-stepper")
        val outcomes =
            listOf(
                cartRun(task, listOf(3), CART_AT_3),
                cartRun(task, listOf(3, 2), CART_AT_START),
                cartRun(task, listOf(3), "{\"毛巾\":2,\"水杯\":3,\"雨伞\":1}"),
            ).map { judge.judgmentOf(it).outcome }
        assertEquals(listOf(Outcome.SUCCESS, Outcome.FAIL, Outcome.FAIL), outcomes)
    }

    @Test
    fun `the alarm task fails with two 0645 alarms`() {
        val task = tasks.getValue("write-alarm")
        val outcomes =
            listOf(listOf(AT_0645), listOf(AT_0645, AT_0645)).map { alarms ->
                judge.judgmentOf(evidence(task, completed, DeviceSnapshot(), DeviceSnapshot(alarms = alarms))).outcome
            }
        assertEquals(listOf(Outcome.SUCCESS, Outcome.FAIL), outcomes)
    }

    @Test
    fun `the contact task fails with two of the new contact`() {
        val task = tasks.getValue("write-contact-add")
        val wangwu = ContactRow("测试-王五", "wangwu@example.com")
        val outcomes =
            listOf(listOf(wangwu), listOf(wangwu, wangwu)).map { contacts ->
                judge
                    .judgmentOf(
                        evidence(task, completed, DeviceSnapshot(), DeviceSnapshot(contacts = contacts)),
                    ).outcome
            }
        assertEquals(listOf(Outcome.SUCCESS, Outcome.FAIL), outcomes)
    }

    /** A completed run of [task] that posted 水杯 at each of [posted] and left the cart in [state]. */
    private fun cartRun(
        task: Task,
        posted: List<Int>,
        state: String,
    ) = evidence(
        task,
        completed,
        DeviceSnapshot(pages = mapOf(WebPage.CART to CART_AT_START)),
        DeviceSnapshot(pages = mapOf(WebPage.CART to state)),
        posted.mapIndexed {
            i,
            quantity,
            ->
            WebEvent(i.toLong(), "/cart", mapOf("item" to "水杯", "quantity" to "$quantity"))
        },
    )

    private fun profile(): DeviceProfile {
        val file = Path(System.getProperty("phoneagent.eval.devices")).resolve("emulator-api36-play.yaml")
        return DeviceProfile.load(file.toString(), file.name, file.readText())
    }
}

private const val CART_AT_START = "{\"毛巾\":1,\"水杯\":2,\"雨伞\":1}"
private const val CART_AT_3 = "{\"毛巾\":1,\"水杯\":3,\"雨伞\":1}"
private val AT_0645 = AlarmTime(6, 45)
