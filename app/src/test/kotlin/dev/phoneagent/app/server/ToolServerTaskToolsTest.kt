package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeRuntime
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.TrackedTask
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/** The hub's server answers the task-level tools from the phone's task slot. */
@RunWith(AndroidJUnit4::class)
class ToolServerTaskToolsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot()
    private val hub = ToolServerHub(context, store, slot)
    private val serving = Serving(hub)
    private val port = freePort()

    @Before
    fun listen() {
        store.save(ToolServerSettings(enabled = true, port = port, confirm = Confirm.REFUSE))
        store.pair(digestOf(TOKEN))
        serving.start()
        awaitUntil("listening") { hub.state.value == ServerState.Listening(port, paused = false) }
    }

    @After
    fun stop() {
        serving.close()
    }

    /** The answer to the JSON-RPC request [body], read until the server closes the connection. */
    private fun answer(body: String): JsonObject {
        val request =
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $TOKEN\r\n" +
                "Content-Type: application/json\r\nMCP-Protocol-Version: 2025-11-25\r\nConnection: close\r\n" +
                "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
        val written =
            connect(port).use { socket ->
                socket.getOutputStream().write(request.toByteArray())
                val until = System.nanoTime() + EXCHANGE_NS
                val read = ByteArrayOutputStream()
                val chunk = ByteArray(CHUNK)
                var n = 0
                while (n >= 0) {
                    check(System.nanoTime() < until) { "the server kept the connection open" }
                    n = socket.getInputStream().read(chunk)
                    if (n > 0) read.write(chunk, 0, n)
                }
                read.toString(Charsets.UTF_8.name())
            }
        val content = written.substringAfter("\r\n\r\n")
        val payload = content.lines().firstOrNull { it.startsWith(DATA) }?.removePrefix(DATA) ?: content
        return Json
            .parseToJsonElement(payload)
            .jsonObject
            .getValue("result")
            .jsonObject
    }

    private fun call(
        tool: String,
        arguments: String,
    ): JsonObject =
        answer("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""")

    private fun JsonObject.isError(): Boolean = this["isError"]?.jsonPrimitive?.content == "true"

    private fun JsonObject.text(): String =
        getValue("content")
            .jsonArray
            .single()
            .jsonObject
            .getValue("text")
            .jsonPrimitive.content

    @Test
    fun theTaskLevelToolsAreListedAfterThePhoneTools() {
        val names =
            answer("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
                .getValue("tools")
                .jsonArray
                .map {
                    it.jsonObject
                        .getValue("name")
                        .jsonPrimitive.content
                }
        assertEquals(listOf(TaskTools.RUN, TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL), names.takeLast(4))
        val phones = names.dropLast(4)
        assertTrue("the phone tools first: $names", phones.isNotEmpty() && phones.none { it in TaskTools.names })
    }

    @Test
    fun taskRunAsksTheSlotForATaskUnattendedAsTheSettingsSayWhenTheCallComes() {
        val refused = call(TaskTools.RUN, """{"prompt":"open settings","maxSteps":5}""")
        assertTrue("the slot is taken: $refused", refused.isError())
        store.save(ToolServerSettings(enabled = true, port = port, confirm = Confirm.ON_PHONE))
        call(TaskTools.RUN, """{"prompt":"open mail"}""")
        assertEquals(
            listOf(
                "open settings" to TaskOptions(unattended = true, maxSteps = 5),
                "open mail" to TaskOptions(unattended = false),
            ),
            slot.runs,
        )
    }

    @Test
    fun theComputerFollowsTheTaskTheSlotGivesAndNoOther() {
        slot.tracked = TrackedTask(RUN, FakeTask(id = RUN), commanded = true)
        val status = call(TaskTools.STATUS, """{"taskId":"run-1"}""")
        assertEquals(RUN, TaskReport.decode(status.text()).taskId)
        assertTrue("another id", call(TaskTools.STATUS, """{"taskId":"pc-1"}""").isError())
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that lets the next run in as it is read
    @Test(timeout = 60_000)
    fun taskCancelOfTheToolTaskReportsTheStopOfTheRunItEndedWithThoughTheControllerTookItOnlyMeanwhile() {
        val session = FakeTask(id = RUN)
        val old = session.run
        val last = FakeRuntime(RUN)
        old.phase.value = Phase.Stopped(StopCause.USER)
        last.phase.value = Phase.Stopped(StopCause.ERROR)
        // The server ended the task with its last run, which the controller has yet to show.
        val tracked = TrackedTask(RUN, session, commanded = false) { last }
        val onRead = AtomicReference<(() -> Unit)?>(null)
        val sampled =
            object : StateFlow<Phase> by old.phase {
                override val value: Phase
                    get() {
                        val sample = old.phase.value
                        onRead.getAndSet(null)?.invoke()
                        return sample
                    }
            }
        tracked.ran(
            object : TaskRuntime by old {
                override val phase = sampled
            },
        )
        slot.tracked = tracked
        // The controller takes the last run as the old one's stop is read; its follower has yet to show it.
        onRead.set { tracked.ran(last) }

        val cancel = TaskReport.decode(call(TaskTools.CANCEL, """{"taskId":"run-1"}""").text())
        val status = TaskReport.decode(call(TaskTools.STATUS, """{"taskId":"run-1"}""").text())
        for (report in listOf(cancel, status)) {
            assertEquals(TaskReport.State.STOPPED, report.state)
            assertEquals(TaskReport.Stop.ERROR, report.stopCause)
        }
        runBlocking {
            withTimeout(5_000) { tracked.follow(MutableStateFlow(TaskView()), MutableStateFlow(null)) }
        }
        val followed = TaskReport.decode(call(TaskTools.STATUS, """{"taskId":"run-1"}""").text())
        assertEquals(TaskReport.Stop.ERROR, followed.stopCause)
    }

    @Test(timeout = 60_000)
    fun taskCancelOfAToolTaskWhoseOnlyRunEndedDoneReportsItDoneThoughItsFollowerShowedNoneOfIt() {
        val session = FakeTask(id = RUN)
        val run = session.run
        session.append(TurnStarted(1), silently = true)
        session.append(TurnEnded(1, TurnEndReason.COMPLETED), silently = true)
        run.phase.value = Phase.Done
        // The task ended at its idle deadline, with the run the controller took; its follower is behind.
        val tracked = TrackedTask(RUN, session, commanded = false) { run }
        tracked.ran(run)
        slot.tracked = tracked

        val told = cancelThenStatus()
        assertEquals(TaskReport.State.DONE, told.first().state)
        assertEquals(TaskReport.State.DONE, told.last().state)
        followOnce(tracked)
        assertEquals("as its follower shows it", listOf(status(), status()), told)
    }

    @Test(timeout = 60_000)
    fun taskCancelOfAToolTaskWhoseResumedRunEndedIdleReportsItIdleNotTheStopOfTheRunBefore() {
        val session = FakeTask(id = RUN)
        val stopped = session.run
        stopped.phase.value = Phase.Stopped(StopCause.USER)
        val last = FakeRuntime(RUN)
        session.append(TurnStarted(1), silently = true)
        session.append(TurnEnded(1, TurnEndReason.STOPPED), silently = true)
        session.append(TurnStarted(2), silently = true)
        session.append(TurnEnded(2, TurnEndReason.LIMIT, "step limit 1 reached"), silently = true)
        last.phase.value = Phase.Idle
        // The run resumed for the calls queued ran out of steps; the controller shows the stop before it.
        val tracked = TrackedTask(RUN, session, commanded = false) { last }
        tracked.ran(stopped)
        followOnce(tracked)
        assertEquals(Phase.Stopped(StopCause.USER), tracked.phase.value)
        slot.tracked = tracked

        val told = cancelThenStatus()
        assertEquals(TaskReport.State.IDLE, told.first().state)
        assertEquals(null, told.first().stopCause)
        assertEquals(TaskReport.State.IDLE, told.last().state)
        tracked.ran(last)
        followOnce(tracked)
        assertEquals("as its follower shows it", listOf(status(), status()), told)
    }

    @Test(timeout = 60_000)
    fun taskCancelOfAToolTaskWhoseToolEndedItsTurnReportsItDoneNotTheRunningItsFollowerShowed() {
        val session = FakeTask(id = RUN)
        val run = session.run
        run.phase.value = Phase.Running(1, 2)
        val tracked = TrackedTask(RUN, session, commanded = false) { run }
        tracked.ran(run)
        followOnce(tracked)
        assertEquals(Phase.Running(1, 2), tracked.phase.value)
        // A tool ended the turn (as handing it to the user does): the task is over; the follower is behind.
        session.append(TurnStarted(1), silently = true)
        session.append(TurnEnded(1, TurnEndReason.END_NOT_DONE, "交给用户"), silently = true)
        run.phase.value = Phase.Done
        slot.tracked = tracked

        val told = cancelThenStatus()
        assertEquals(TaskReport.State.DONE, told.first().state)
        assertEquals("交给用户", told.first().answer)
        assertEquals(TaskReport.State.DONE, told.last().state)
        followOnce(tracked)
        assertEquals("as its follower shows it", listOf(status(), status()), told)
    }

    /** `task_cancel` of [RUN], then `task_status` right after. */
    private fun cancelThenStatus(): List<TaskReport> =
        listOf(TaskReport.decode(call(TaskTools.CANCEL, """{"taskId":"run-1"}""").text()), status())

    private fun status(): TaskReport = TaskReport.decode(call(TaskTools.STATUS, """{"taskId":"run-1"}""").text())

    /** Lets [tracked]'s follower look once, as the controller's slot follows the task it shows. */
    private fun followOnce(tracked: TrackedTask) {
        runBlocking {
            launch(start = CoroutineStart.UNDISPATCHED) {
                tracked.follow(MutableStateFlow(TaskView()), MutableStateFlow(tracked))
            }.cancel()
        }
    }
}

private val RUN = TaskId("run-1")
private const val DATA = "data: "
private const val CHUNK = 4096
private const val EXCHANGE_NS = 10_000_000_000L
