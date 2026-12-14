package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.ToolServerStatus
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

/** The phone's task slot is free once the tool server is not paused and the last run's task ended. */
class PhoneTaskSlotTest {
    private val adb = FakeAdb()
    private val tools = FakeTaskTools()
    private val slot = PhoneTaskSlot(ToolServer(adb) {}, tools)

    @Test
    fun `a server that serves and a last task that ended leave the slot free`() {
        adb.answer(line(ToolServerStatus), status("listening"))
        tools.next(report(TaskReport.State.STOPPED))
        assertDoesNotThrow { runBlocking { slot.check(null) } }
        assertEquals(emptyList<String>(), tools.calls)
        assertDoesNotThrow { runBlocking { slot.check(TaskId(LAST)) } }
        assertEquals(listOf("status $LAST"), tools.calls)
    }

    @Test
    fun `a paused server or a last task that still runs or waits takes the slot`() {
        adb.answer(line(ToolServerStatus), out(status("paused")), out(status("listening")))
        val paused = assertThrows<DeviceStateException> { runBlocking { slot.check(TaskId(LAST)) } }
        assertEquals("the tool server is paused", paused.message)
        assertEquals(emptyList<String>(), tools.calls)
        tools.next(report(TaskReport.State.RUNNING))
        tools.next(report(TaskReport.State.WAITING_FOR_USER))
        val running = assertThrows<DeviceStateException> { runBlocking { slot.check(TaskId(LAST)) } }
        assertEquals("the phone's task $LAST is running", running.message)
        val waiting = assertThrows<DeviceStateException> { runBlocking { slot.check(TaskId(LAST)) } }
        assertEquals("the phone's task $LAST is waiting_for_user", waiting.message)
    }

    private companion object {
        const val LAST = "phone-task-1"

        fun status(state: String) =
            "Result: Bundle[{state=$state, enabled=true, paired=true, port=27311, serving=${state == "listening"}}]\n"

        fun report(state: TaskReport.State) = TaskReport(TaskId(LAST), state, null, null, null, null, 1, 1, 1, 1, null)
    }
}
