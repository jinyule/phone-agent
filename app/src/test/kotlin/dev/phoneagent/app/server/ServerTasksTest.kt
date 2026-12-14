package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What each start of the server gives the computer's tasks, read where the tasks open, with no socket. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ServerTasksTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)

    @Test
    fun theComputersTasksSeeScreenshotsOnlyWhenTheSettingSays() =
        runTest {
            store.pair(digestOf(TOKEN))
            for (screenshots in listOf(false, true)) {
                store.save(ToolServerSettings(enabled = true, screenshots = screenshots))
                val lane = StandardTestDispatcher(testScheduler)
                val slot = RecordingSlot()
                val seen = mutableListOf<Boolean>()
                val parts =
                    FakeParts {
                        object : ClientLauncher {
                            override suspend fun launch(model: ChatModel): ClientLaunch? =
                                null.also { seen += model.info.capabilities.vision }

                            override fun withdraw(launch: ClientLaunch): Unit = error("nothing is launched")
                        }
                    }
                val hub = ToolServerHub(context, store, slot, lane, lane, parts)
                val serving = launch(lane) { hub.serve() }
                runCurrent()
                val served = checkNotNull(slot.served as? ServerTasks) { "the computer's tasks are served" }
                served.tasks.submit(observeCall())
                assertEquals("screenshots $screenshots", listOf(screenshots), seen)
                serving.cancelAndJoin()
            }
        }

    @Test
    fun aTakeOverWaitingForTheTasksLockIsNotWithdrawnByAllowingAndAPauseIs() =
        runTest {
            store.pair(digestOf(TOKEN))
            store.save(ToolServerSettings(enabled = true))
            for (takingOver in listOf(true, false)) {
                val lane = StandardTestDispatcher(testScheduler)
                val slot = RecordingSlot()
                val opening = CompletableDeferred<Unit>()
                val parts =
                    FakeParts {
                        object : ClientLauncher {
                            // Holds the tasks' lock until the gate opens; the slot is taken then.
                            override suspend fun launch(model: ChatModel): ClientLaunch? = opening.await().let { null }

                            override fun withdraw(launch: ClientLaunch): Unit = error("nothing is launched")
                        }
                    }
                val hub = ToolServerHub(context, store, slot, lane, lane, parts)
                val serving = launch(lane) { hub.serve() }
                runCurrent()
                val served = checkNotNull(slot.served as? ServerTasks) { "the computer's tasks are served" }
                val call = launch(lane) { served.tasks.submit(observeCall()) }
                runCurrent()
                val pause = launch(lane) { if (takingOver) served.takeOver() else served.pause() }
                runCurrent()
                assertTrue("asked for, waiting for the lock", served.paused)

                served.allow()
                assertEquals("taking over $takingOver: still asked for", takingOver, served.paused)
                opening.complete(Unit)
                runCurrent()
                assertTrue(pause.isCompleted && call.isCompleted)
                assertEquals("taking over $takingOver: paused", takingOver, served.tasks.paused.value)
                serving.cancelAndJoin()
            }
        }
}
