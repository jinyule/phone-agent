package dev.phoneagent.app.adapters.screen

import android.content.Intent
import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds
import dev.phoneagent.privileged.StartResult as HelperStart

/**
 * A launch the helper refuses on the agent display, through the real port and the agent loop, as
 * the next model request carries it: each kind of refusal is told in its own fixed words, the same
 * whether or not a screen was read back, and what to do next depends on whether an app or a link
 * (or a system intent) was opened. The result is rebuilt from the log, has no screen, and names no
 * page, permission or app op.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LaunchRefusalToolTest {
    /** One launch: the helper's answer (or the chooser), the tool and its arguments. */
    private data class Cell(
        val name: String,
        val answer: Int,
        val tool: String,
        val args: String,
        val expected: String,
        val resolves: String = "com.clock",
    )

    /**
     * Runs one task whose model makes [cell]'s call, then answers; the call's recorded result,
     * the part the next request carried for it, and the outcome the port logged.
     */
    private suspend fun TestScope.run(cell: Cell): Triple<ToolResult, Part.ToolResult, ScreenLaunched> {
        val host = FakeHost(sizes = mapOf(AGENT to Size(GEOMETRY.width, GEOMETRY.height)))
        val launcher = node("android.widget.FrameLayout", GEOMETRY.pixels, LAUNCHER)
        launcher.with(button("Home", Rect(0, 0, 500, 100), LAUNCHER))
        host.windows = mapOf(AGENT to listOf(window(launcher, id = 1, layer = 1, displayId = AGENT)))
        val model = FakeChatModel().calls(call(CALL.value, cell.tool, cell.args)).answers("Done")
        val product = assemble(model, ProductConfig(setOf(OWN), setOf("PhoneAgent")))
        val port = port(host, cell, product.analyzer)
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("sessions/launch-refused"))
        val setup =
            product.setup(
                TaskId("task"),
                files,
                port,
                surfaces = null,
                apps = null,
                clock = Clock { currentTime },
                timeSource = testScheduler.timeSource,
            )
        val loopJob = Job(coroutineContext[Job])
        val loop =
            AgentLoop.start(
                setup,
                SessionId("session"),
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                CoroutineScope(coroutineContext + loopJob),
            )
        try {
            loop.followup(UserInput(listOf(Part.Text("Open it."))))
            withTimeout(25_000) { loop.phase.first { it == Phase.Done } }
            loop.stop(StopCause.USER)
            withTimeout(2_000) { loop.phase.first { it is Phase.Stopped } }
        } finally {
            withTimeout(2_000) { loopJob.cancelAndJoin() }
        }
        model.assertConsumed()
        val events = SessionStore.read(files).records.map { it.event }
        val recorded = events.filterIsInstance<ToolResultRecorded>().single { it.callId == CALL }.result
        val sent =
            model.requests
                .last()
                .messages
                .flatMap { it.parts }
                .filterIsInstance<Part.ToolResult>()
                .single { it.id == CALL }
        return Triple(recorded, sent, events.filterIsInstance<ScreenLaunched>().single())
    }

    /** The agent display's port of [host], through a helper that answers [cell]'s start. */
    private fun TestScope.port(
        host: FakeHost,
        cell: Cell,
        analyzer: SnapshotAnalyzer,
    ): AndroidScreen {
        val helper = FakeHelperCore()
        helper.startAnswer = cell.answer
        val base =
            object : ScreenSystem by TestSystem() {
                override fun resolvedPackage(intent: Intent): String? = intent.`package` ?: cell.resolves
            }
        return AndroidScreen(
            surface = SurfaceRef(AGENT, SurfaceKind.AGENT),
            connection = { host },
            system = HelperScreenSystem(base, helper) {},
            analyzer = analyzer,
            options =
                AndroidScreen.Options(
                    injector = HelperInput(helper),
                    io = StandardTestDispatcher(testScheduler),
                    clock = testScheduler.timeSource,
                ),
        )
    }

    @Test
    fun eachRefusalReachesTheModelInItsOwnWords() =
        runTest(timeout = 60.seconds) {
            val wrong = ArrayList<String>()
            for (cell in CELLS) {
                val (recorded, sent, launched) = run(cell)
                val text = (sent.parts.first() as? Part.Text)?.text
                val problems =
                    listOfNotNull(
                        "read a screen back".takeIf { launched.outcome.after != null },
                        "not rebuilt from the log".takeIf { recorded.toPart(CALL) != sent },
                        "status ${recorded.status}".takeIf { recorded.status != ToolStatus.REFUSED },
                        "not an error".takeIf { !sent.isError },
                        "has a screen".takeIf { recorded.details?.containsKey(ToolResult.SCREEN) == true },
                        "text: $text".takeIf { text != cell.expected },
                    )
                if (problems.isNotEmpty()) wrong += "${cell.name}: ${problems.joinToString("; ")}"
            }

            assertEquals(emptyList<String>(), wrong)
        }

    private companion object {
        const val AGENT = 11
        const val LAUNCHER = "com.launcher"
        val CALL = ToolCallId("launch-call")

        const val APP = """{"app":"com.mail","reason":"open the mail app"}"""
        const val LINK = """{"link":"https://example.com/a","reason":"open the page"}"""
        const val TIMER = """{"kind":"timer","seconds":60,"reason":"set a timer"}"""

        const val NO_RETRY = "不要重试同一个动作，换个办法，或者 end_not_done。"
        const val APP_CANNOT = "这个 App 这样打不开，不要再用 phone_launch 打开它；换个办法，或者 end_not_done。"
        const val FROM_THE_APP =
            "不要重试同一个动作；先用 phone_launch app=… 打开能打开它的 App（不知道包名先用 phone_apps 查），再从 App 里进到这一页。"
        const val PICK_ONE = "不要重试同一个动作；用 phone_launch app=… 打开其中一个 App（不知道包名先用 phone_apps 查）。"
        const val SWIPE_AWAY =
            "用 ask_user 请用户在最近任务里把这个 App 划掉（这样会在那边关掉它），然后再打开一次；" +
                "用户做不到就 end_not_done（cause 用 blocked，summary 说明卡在哪、用户可以怎么办）。"

        const val IN_USE_ON_MAIN =
            "the user has this app open on their screen right now; it cannot be opened in the background"
        const val IN_USE_BY_AGENT = "another task is using this app"
        const val TASK_ELSEWHERE =
            "the page it opens reuses its app's one task, which may be open outside the background display " +
                "(on the user's screen or in their recent apps), so it was not opened here"
        const val LOCKED =
            "the phone is locked, or PhoneAgent cannot confirm that it is unlocked; nothing is opened then"
        const val NOT_EXPORTED = "the page it opens is internal to its app, which does not let other apps open it"
        const val PERMISSION_NOT_HELD =
            "its app lets only apps holding a certain permission open the page it opens, " +
                "and PhoneAgent does not hold it"
        const val APP_OP_UNCONFIRMED =
            "PhoneAgent cannot confirm that it may use a permission needed to open it: " +
                "the phone does not allow it, or does not tell"
        const val ACTION_PERMISSION_NOT_HELD =
            "it needs a permission that PhoneAgent asks for and the user has not granted"
        const val REQUEST_REFUSED =
            "the request to open it was refused (data that cannot be passed, several pages of the app that could " +
                "open it, or an app name that is not taken)"
        const val NO_DEFAULT_APP = "several apps can open it and none is the default"

        fun line(
            hint: String,
            next: String,
        ): String = "手机拒绝打开它：$hint。$next"

        /** The page kinds: told to open the app first for a link or an intent, not for an app. */
        val PAGES =
            listOf(
                Triple("NOT_EXPORTED", HelperStart.NOT_EXPORTED, NOT_EXPORTED),
                Triple("PERMISSION_NOT_HELD", HelperStart.PERMISSION_NOT_HELD, PERMISSION_NOT_HELD),
                Triple("APP_OP_DENIED", HelperStart.APP_OP_DENIED, APP_OP_UNCONFIRMED),
                Triple(
                    "ACTION_PERMISSION_NOT_HELD",
                    HelperStart.ACTION_PERMISSION_NOT_HELD,
                    ACTION_PERMISSION_NOT_HELD,
                ),
            )

        /** A launch of the app, answered [code]. */
        fun app(
            name: String,
            code: Int,
            expected: String,
        ) = Cell("$name app", code, "phone_launch", APP, expected)

        /** A launch of the link, answered [code]. */
        fun link(
            name: String,
            code: Int,
            expected: String,
            resolves: String = "com.clock",
        ) = Cell("$name link", code, "phone_launch", LINK, expected, resolves)

        /** A system intent, answered [code]. */
        fun intent(
            name: String,
            code: Int,
            expected: String,
            resolves: String = "com.clock",
        ) = Cell("$name intent", code, "phone_intent", TIMER, expected, resolves)

        val CELLS: List<Cell> =
            listOf(
                app("IN_USE_ON_MAIN", HelperStart.IN_USE_ON_MAIN, line(IN_USE_ON_MAIN, NO_RETRY)),
                link("IN_USE_ON_MAIN", HelperStart.IN_USE_ON_MAIN, line(IN_USE_ON_MAIN, NO_RETRY)),
                app("IN_USE_BY_AGENT", HelperStart.IN_USE_BY_AGENT, line(IN_USE_BY_AGENT, NO_RETRY)),
                app("TASK_ELSEWHERE", HelperStart.TASK_ELSEWHERE, line(TASK_ELSEWHERE, SWIPE_AWAY)),
                link("TASK_ELSEWHERE", HelperStart.TASK_ELSEWHERE, line(TASK_ELSEWHERE, SWIPE_AWAY)),
                app("LOCKED", HelperStart.LOCKED, line(LOCKED, NO_RETRY)),
                app("REFUSED", HelperStart.REFUSED, line(REQUEST_REFUSED, NO_RETRY)),
                intent("REFUSED", HelperStart.REFUSED, line(REQUEST_REFUSED, NO_RETRY)),
            ) +
                PAGES.flatMap { (name, code, hint) ->
                    listOf(
                        app(name, code, line(hint, APP_CANNOT)),
                        link(name, code, line(hint, FROM_THE_APP)),
                        intent(name, code, line(hint, FROM_THE_APP)),
                    )
                } +
                listOf(
                    link("chooser", HelperStart.OK, line(NO_DEFAULT_APP, PICK_ONE), resolves = "android"),
                    intent("chooser", HelperStart.OK, line(NO_DEFAULT_APP, PICK_ONE), resolves = "android"),
                )
    }
}
