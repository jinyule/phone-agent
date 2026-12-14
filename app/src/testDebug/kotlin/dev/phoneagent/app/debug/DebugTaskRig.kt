package dev.phoneagent.app.debug

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.DEBUG_TASK_AUTHORITY
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.session.SessionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * The app's task behind a [DebugTaskProvider]: [tasks] is the process's controller, on the main
 * thread as in the app, and [task] the fake task it runs ([next] instead, once set). The caller's
 * uid is the test's to set.
 */
internal class DebugTaskRig {
    val context: Context = ApplicationProvider.getApplicationContext()
    val provider: DebugTaskProvider =
        Robolectric.setupContentProvider(DebugTaskProvider::class.java, DEBUG_TASK_AUTHORITY)
    val task = FakeTask()

    /** The task the controller opens next, when not [task]. */
    var next: FakeTask? = null
    val tasks =
        TaskController(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) { _, _ -> (next ?: task).started }

    init {
        Tasks.install(context, tasks)
    }

    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Starts the task, so it has a run to answer. */
    fun start() {
        tasks.send("a")
        idle()
    }

    /** Logs [event], which asks prompt [id], and has the run of [on] wait on it. */
    fun waitOn(
        on: FakeTask,
        event: SessionEvent,
        id: PromptId,
    ) {
        on.append(event, silently = true)
        on.run.phase.value = Phase.Waiting(WaitReason.USER, id)
        idle()
    }

    /** Logs [event], which asks prompt [id], and has the run of [task] wait on it. */
    fun waitOn(
        event: SessionEvent,
        id: PromptId,
    ) = waitOn(task, event, id)

    fun uri(path: String): Uri = Uri.parse("content://$DEBUG_TASK_AUTHORITY/$path")

    /** What `content read` of [path] prints. */
    fun read(path: String): String = line(provider.openFile(uri(path), "r"))

    /** The outcome `content call` of `answer` with [request] prints. */
    fun answer(request: String?): String? =
        provider.call(DebugTaskProvider.ANSWER, request, null).getString(DebugTaskProvider.OUTCOME)

    /**
     * The first line from [reply]. Robolectric's pipe is a temporary file, so a read that comes
     * before the provider's writer thread sees the end of the file: keep reading until the line ends.
     */
    private fun line(reply: ParcelFileDescriptor): String =
        ParcelFileDescriptor.AutoCloseInputStream(reply).use { input ->
            val out = ByteArrayOutputStream()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_SECONDS)
            while (!out.toByteArray().toString(Charsets.UTF_8).endsWith("\n") && System.nanoTime() < deadline) {
                val next = input.read()
                if (next < 0) Thread.sleep(POLL_MILLIS) else out.write(next)
            }
            out.toByteArray().toString(Charsets.UTF_8)
        }

    companion object {
        const val APP_UID = 10_123
        const val READ_SECONDS = 5L
        const val POLL_MILLIS = 10L
    }
}
