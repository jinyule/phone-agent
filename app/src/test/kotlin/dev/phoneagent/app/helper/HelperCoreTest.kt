package dev.phoneagent.app.helper

import android.Manifest
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.DeadObjectException
import android.view.Surface
import dev.phoneagent.privileged.ArrivalKeys
import dev.phoneagent.privileged.GrantResult
import dev.phoneagent.privileged.IPrivilegedCore
import dev.phoneagent.privileged.MuteResult
import dev.phoneagent.privileged.PrivilegedError
import dev.phoneagent.privileged.PrivilegedProtocol
import dev.phoneagent.privileged.ProbeKeys
import dev.phoneagent.privileged.TaskOnTop
import dev.phoneagent.privileged.TopTaskState
import dev.phoneagent.privileged.handoff.AppBuild
import dev.phoneagent.privileged.handoff.HandoffBundles
import dev.phoneagent.privileged.handoff.HandoffContract
import dev.phoneagent.privileged.handoff.HandoffNonces
import dev.phoneagent.privileged.handoff.HelperOffer
import dev.phoneagent.privileged.handoff.NonceSlots
import dev.phoneagent.privileged.handoff.NonceStore
import dev.phoneagent.privileged.handoff.Nonces
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HelperCoreTest {
    private val surface = Surface(SurfaceTexture(0))

    private fun probeReply(
        ok: Boolean,
        steps: Array<String?>?,
        results: Array<String?>?,
    ): Bundle =
        Bundle().apply {
            putBoolean(ProbeKeys.OK, ok)
            steps?.let { putStringArray(ProbeKeys.STEPS, it) }
            results?.let { putStringArray(ProbeKeys.RESULTS, it) }
        }

    @Test
    fun aProbeReplyListsItsStepsAndTheFailedOnes() {
        val report =
            ProbeReport.of(
                probeReply(
                    ok = false,
                    steps = arrayOf(ProbeKeys.Step.DISPLAY, ProbeKeys.Step.INPUT, null),
                    results = arrayOf(ProbeKeys.RESULT_OK, "injectInputEvent refused", null),
                ),
            )

        assertFalse(report.ok)
        assertEquals(
            listOf(
                ProbeKeys.Step.DISPLAY to ProbeKeys.RESULT_OK,
                ProbeKeys.Step.INPUT to "injectInputEvent refused",
                "unnamed step" to "no result",
            ),
            report.steps,
        )
        assertEquals(listOf("input: injectInputEvent refused", "unnamed step: no result"), report.failures)
    }

    @Test
    fun aProbeReplyThatPassesIsOk() {
        val report =
            ProbeReport.of(probeReply(true, arrayOf(ProbeKeys.Step.DISPLAY), arrayOf(ProbeKeys.RESULT_OK)))

        assertTrue(report.ok)
        assertEquals(emptyList<String>(), report.failures)
    }

    @Test
    fun aProbeReplyWithoutMatchingArraysIsNotOkWhateverItsFlagSays() {
        val replies =
            listOf(
                probeReply(true, null, arrayOf(ProbeKeys.RESULT_OK)),
                probeReply(true, arrayOf(ProbeKeys.Step.DISPLAY), null),
                probeReply(true, arrayOf(ProbeKeys.Step.DISPLAY), arrayOf(ProbeKeys.RESULT_OK, ProbeKeys.RESULT_OK)),
                Bundle(),
            )
        val reports = replies.map(ProbeReport::of)

        assertEquals(listOf(false, false, false, false), reports.map { it.ok })
        reports.forEach {
            assertEquals(listOf("reply: the helper's probe reply has no matching steps and results"), it.failures)
        }
    }

    /** Answers every call as told and records what it was given; [fail] makes every call throw instead. */
    private class AnsweringHelper : IPrivilegedCore.Stub() {
        val started = ArrayList<Triple<Int, Int, Boolean>>()
        val strokes = ArrayList<List<Any?>>()
        var probeReply: Bundle? = null
        var arrivalsReply: Bundle? = Bundle()
        var topReply: TaskOnTop? = TaskOnTop()
        var muteReply: Int = MuteResult.DONE
        val arrivalsAsked = ArrayList<Long>()
        val granted = ArrayList<String?>()
        var fail: Exception? = null

        private fun <T> answer(value: T): T {
            fail?.let { throw it }
            return value
        }

        override fun protocolVersion(): Int = answer(PrivilegedProtocol.VERSION)

        override fun identity(): IntArray = answer(intArrayOf(HandoffContract.SHELL_UID, 31))

        override fun releaseAll() = answer(Unit)

        override fun shutdown() = answer(Unit)

        override fun probe(): Bundle? = answer(probeReply)

        override fun createDisplay(
            s: Surface?,
            w: Int,
            h: Int,
            dpi: Int,
        ): Int = answer(w + h + dpi)

        override fun releaseDisplay(displayId: Int) = answer(Unit)

        override fun startActivity(
            displayId: Int,
            intent: Intent?,
            userId: Int,
            cold: Boolean,
        ): Int {
            started += Triple(displayId, userId, cold)
            return answer(4)
        }

        override fun topTask(displayId: Int): Int = answer(displayId * 10)

        override fun moveTask(
            taskId: Int,
            displayId: Int,
        ): Boolean = answer(taskId == 7 && displayId == 0)

        override fun watchMainScreen(windowMs: Int): Int = answer(windowMs / 1_000)

        override fun mainArrivals(sinceUptimeMs: Long): Bundle? {
            arrivalsAsked += sinceUptimeMs
            return answer(arrivalsReply)
        }

        override fun injectStroke(
            displayId: Int,
            xs: IntArray?,
            ys: IntArray?,
            t: LongArray?,
        ): Boolean {
            strokes += listOf(displayId, xs, ys, t)
            return answer(true)
        }

        override fun injectKey(
            displayId: Int,
            keyCode: Int,
        ): Boolean = answer(keyCode == 4)

        override fun setAudioMuted(
            pkg: String?,
            muted: Boolean,
        ): Int = answer(if (pkg == "com.example" && muted) muteReply else MuteResult.NOT_DONE)

        override fun grantSelf(permission: String?): Int {
            granted += permission
            return answer(
                if (permission ==
                    Manifest.permission.WRITE_SECURE_SETTINGS
                ) {
                    GrantResult.GRANTED
                } else {
                    GrantResult.NOT_ALLOWED
                },
            )
        }

        override fun taskOnTop(displayId: Int): TaskOnTop? = answer(topReply)
    }

    @Test
    fun eachMuteResultIsTheAnswerItNamesAndANumberNotKnownIsUncertain() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)

        val answers =
            listOf(MuteResult.DONE, MuteResult.NOT_DONE, MuteResult.IGNORED, MuteResult.UNCERTAIN, 4, -1).map {
                helper.muteReply = it
                "$it ${core.setAudioMuted("com.example", true)}"
            }

        assertEquals(
            listOf("0 DONE", "1 NOT_DONE", "2 IGNORED", "3 UNCERTAIN", "4 UNCERTAIN", "-1 UNCERTAIN"),
            answers,
        )
    }

    @Test
    fun callsReachTheHelperWithTheHelpersOwnUserAndReturnItsAnswers() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)

        assertEquals(31, core.pid)
        assertEquals(4, core.startActivity(11, Intent(Intent.ACTION_MAIN), cold = true))
        assertEquals(listOf(Triple(11, -2, true)), helper.started)
        assertEquals(110, core.topTask(11))
        assertTrue(core.moveTask(7, 0))
        assertFalse(core.moveTask(7, 11))
        assertTrue(core.injectKey(11, 4))
        assertEquals(MuteAnswer.DONE, core.setAudioMuted("com.example", true))
        assertEquals(MuteAnswer.NOT_DONE, core.setAudioMuted("com.example", false))
        assertEquals(360 + 720 + 160, core.createDisplay(surface, 360, 720, 160))
        assertTrue(core.injectStroke(11, intArrayOf(1, 2), intArrayOf(3, 4), longArrayOf(0, 50)))
        assertEquals(11, helper.strokes.single()[0])
        assertArrayEquals(longArrayOf(0, 50), helper.strokes.single()[3] as LongArray)
        core.releaseDisplay(11)
    }

    @Test
    fun aGrantReachesTheHelperWithThePermissionAndReturnsItsAnswer() {
        val helper = AnsweringHelper()
        val grant = AidlSelfGrant(helper)

        assertEquals(GrantResult.GRANTED, grant.grantSelf(Manifest.permission.WRITE_SECURE_SETTINGS))
        assertEquals(GrantResult.NOT_ALLOWED, grant.grantSelf("android.permission.CAMERA"))
        assertEquals(listOf(Manifest.permission.WRITE_SECURE_SETTINGS, "android.permission.CAMERA"), helper.granted)
    }

    /** A `mainArrivals` reply with two tasks; [drop] leaves out that key, [short] that key's last entry. */
    private fun arrivalsReply(
        drop: String? = null,
        short: String? = null,
    ): Bundle =
        Bundle().apply {
            fun <T> two(
                key: String,
                all: T,
                cut: T,
                put: (String, T) -> Unit,
            ) {
                when (key) {
                    drop -> Unit
                    short -> put(key, cut)
                    else -> put(key, all)
                }
            }
            two(ArrivalKeys.TASK, intArrayOf(7, 8), intArrayOf(7), ::putIntArray)
            two(ArrivalKeys.PACKAGE, arrayOf("com.chat", null), arrayOf<String?>("com.chat"), ::putStringArray)
            val bases = arrayOf<String?>("com.chat", "com.mail")
            two(ArrivalKeys.BASE_PACKAGE, bases, arrayOf<String?>("com.chat"), ::putStringArray)
            val activities = arrayOf<String?>("com.chat.Main", null)
            two(ArrivalKeys.ACTIVITY, activities, arrayOf<String?>("com.chat.Main"), ::putStringArray)
            two(ArrivalKeys.USER, intArrayOf(0, 10), intArrayOf(0), ::putIntArray)
            two(ArrivalKeys.AT, longArrayOf(1_500, 1_900), longArrayOf(1_500), ::putLongArray)
            two(ArrivalKeys.FROM, intArrayOf(ArrivalKeys.FROM_NEW, 0), intArrayOf(-1), ::putIntArray)
            two(ArrivalKeys.SAME_TASK, booleanArrayOf(false, true), booleanArrayOf(false), ::putBooleanArray)
            two(ArrivalKeys.STANDARD, booleanArrayOf(true, false), booleanArrayOf(true), ::putBooleanArray)
            two(ArrivalKeys.NOW, intArrayOf(0, 12), intArrayOf(0), ::putIntArray)
            two(ArrivalKeys.SEQ, longArrayOf(4, 9), longArrayOf(4), ::putLongArray)
            putBoolean(ArrivalKeys.LISTENING, true)
        }

    @Test
    fun theMainDisplayIsWatchedAndItsArrivalsReadEntryByEntry() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        helper.arrivalsReply = arrivalsReply()

        assertEquals(6, core.watchMainScreen(6_000))
        val read = core.mainArrivals(1_234)

        assertEquals(listOf(1_234L), helper.arrivalsAsked)
        assertEquals(
            MainArrivals(
                listOf(
                    MainArrival(
                        7,
                        "com.chat",
                        0,
                        1_500,
                        ArrivalKeys.FROM_NEW,
                        sameTask = false,
                        standard = true,
                        now = 0,
                        basePackage = "com.chat",
                        seq = 4,
                        activity = "com.chat.Main",
                    ),
                    MainArrival(
                        8,
                        null,
                        10,
                        1_900,
                        0,
                        sameTask = true,
                        standard = false,
                        now = 12,
                        basePackage = "com.mail",
                        seq = 9,
                    ),
                ),
                listening = true,
            ),
            read,
        )
        helper.arrivalsReply = arrivalsReply().apply { remove(ArrivalKeys.LISTENING) }
        assertFalse("without the flag the window counts as polled", core.mainArrivals(0).listening)
    }

    @Test
    fun anArrivalsReplyWhoseArraysDoNotLineUpIsNoAnswer() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        val keys =
            listOf(
                ArrivalKeys.TASK,
                ArrivalKeys.PACKAGE,
                ArrivalKeys.BASE_PACKAGE,
                ArrivalKeys.ACTIVITY,
                ArrivalKeys.USER,
                ArrivalKeys.AT,
                ArrivalKeys.FROM,
                ArrivalKeys.SAME_TASK,
                ArrivalKeys.STANDARD,
                ArrivalKeys.NOW,
                ArrivalKeys.SEQ,
            )
        val replies =
            keys.flatMap { key ->
                listOf(
                    "no $key" to arrivalsReply(drop = key),
                    "short $key" to arrivalsReply(short = key),
                )
            } +
                ("no reply" to null)
        val read = ArrayList<String>()
        for ((name, reply) in replies) {
            helper.arrivalsReply = reply
            val thrown = runCatching { core.mainArrivals(0) }.exceptionOrNull()
            if (thrown !is HelperCallException || !thrown.message.orEmpty().startsWith("mainArrivals: ")) read += name
        }

        assertEquals("every reply that does not line up fails as unanswered", emptyList<String>(), read)
    }

    @Test
    fun anArrivalsReplyWhoseNumbersDoNotGoUpIsNoAnswer() {
        // The helper numbers its arrivals one more for each: a reply with a number again, or one
        // going down, is not one of its replies.
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        val read = ArrayList<String>()
        for (numbers in listOf(longArrayOf(9, 4), longArrayOf(4, 4))) {
            helper.arrivalsReply = arrivalsReply().apply { putLongArray(ArrivalKeys.SEQ, numbers) }
            val thrown = runCatching { core.mainArrivals(0) }.exceptionOrNull()
            if (thrown !is HelperCallException || !thrown.message.orEmpty().startsWith("mainArrivals: ")) {
                read += numbers.joinToString(" ")
            }
        }

        assertEquals("numbers that do not go up fail as unanswered", emptyList<String>(), read)
    }

    @Test
    fun anArrivalsReplyNumberedFromZeroIsRead() {
        // A new helper numbers its first arrival 0. A refused reply throws; it is caught here, so
        // that refusing this one fails the assertion.
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        helper.arrivalsReply = arrivalsReply().apply { putLongArray(ArrivalKeys.SEQ, longArrayOf(0, 1)) }

        val read = runCatching { core.mainArrivals(0) }.getOrNull()

        assertEquals("the numbers read", listOf(0L, 1L), read?.arrivals?.map { it.seq })
    }

    @Test
    fun anArrivalsReplyWithANegativeNumberIsNoAnswer() {
        // The helper numbers from 0: a negative number is not one of its replies, also when the
        // numbers go up, as they would after the count ran over.
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        val read = ArrayList<String>()
        for (numbers in listOf(longArrayOf(-1, 0), longArrayOf(Long.MIN_VALUE, Long.MIN_VALUE + 1))) {
            helper.arrivalsReply = arrivalsReply().apply { putLongArray(ArrivalKeys.SEQ, numbers) }
            val thrown = runCatching { core.mainArrivals(0) }.exceptionOrNull()
            if (thrown !is HelperCallException || !thrown.message.orEmpty().startsWith("mainArrivals: ")) {
                read += numbers.joinToString(" ")
            }
        }

        assertEquals("negative numbers fail as unanswered", emptyList<String>(), read)
    }

    private fun topReply(
        state: Int,
        taskId: Int = -1,
        packages: Array<String?>? = null,
        others: Array<String?>? = null,
        complete: Boolean = false,
    ): TaskOnTop =
        TaskOnTop().also {
            it.state = state
            it.taskId = taskId
            it.packages = packages
            it.others = others
            it.complete = complete
        }

    @Test
    fun aTaskOnTopIsReadAsTheHelperGivesIt() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        val replies =
            listOf(
                topReply(
                    TopTaskState.ON_TOP,
                    77,
                    arrayOf("com.picker", "com.mail"),
                    arrayOf("com.video", "com.mail"),
                    complete = true,
                ),
                topReply(TopTaskState.ON_TOP, 0, arrayOf(), arrayOf()),
                topReply(TopTaskState.EMPTY),
                topReply(TopTaskState.UNKNOWN),
                TaskOnTop(),
            )

        val read =
            replies.map {
                helper.topReply = it
                core.taskOnTop(11)
            }

        assertEquals(
            listOf(
                TopTask.On(77, listOf("com.picker", "com.mail"), setOf("com.video", "com.mail"), complete = true),
                TopTask.On(0, emptyList(), emptySet(), complete = false),
                TopTask.Empty,
                TopTask.Unknown,
                TopTask.Unknown,
            ),
            read,
        )
    }

    @Test
    fun aTaskOnTopReplyNotAsTheHelperGivesItIsNoAnswer() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        val on = TopTaskState.ON_TOP
        val replies =
            listOf(
                "no reply" to null,
                "an unknown state" to topReply(OTHER_STATE, 77, arrayOf("com.mail"), arrayOf()),
                "no task id" to topReply(on, -1, arrayOf("com.mail"), arrayOf()),
                "no packages" to topReply(on, 77, null, arrayOf()),
                "a null package" to topReply(on, 77, arrayOf("com.mail", null), arrayOf()),
                "no others" to topReply(on, 77, arrayOf("com.mail"), null),
                "a null other" to topReply(on, 77, arrayOf("com.mail"), arrayOf(null)),
            )
        val read = ArrayList<String>()
        for ((name, reply) in replies) {
            helper.topReply = reply
            val thrown = runCatching { core.taskOnTop(11) }.exceptionOrNull()
            if (thrown !is HelperCallException || !thrown.message.orEmpty().startsWith("taskOnTop: ")) read += name
        }

        assertEquals("every reply not as the helper gives it fails as unanswered", emptyList<String>(), read)
    }

    @Test
    fun aProbeWithoutAReplyIsNotOk() {
        assertFalse(AidlHelperCore(AnsweringHelper(), pid = 31).probe().ok)
    }

    @Test
    fun aHelperThatDiedOrThrewEndsTheCallWithOneException() {
        val helper = AnsweringHelper()
        val core = AidlHelperCore(helper, pid = 31)
        val grant = AidlSelfGrant(helper)
        val calls: List<Pair<String, () -> Any>> =
            listOf(
                "probe" to { core.probe() },
                "createDisplay" to { core.createDisplay(surface, 360, 720, 160) },
                "releaseDisplay" to { core.releaseDisplay(11) },
                "startActivity" to { core.startActivity(11, Intent(), cold = false) },
                "topTask" to { core.topTask(11) },
                "moveTask" to { core.moveTask(7, 0) },
                "injectStroke" to { core.injectStroke(11, intArrayOf(1, 1), intArrayOf(1, 1), longArrayOf(0, 1)) },
                "injectKey" to { core.injectKey(11, 4) },
                "setAudioMuted" to { core.setAudioMuted("com.example", true) },
                "watchMainScreen" to { core.watchMainScreen(6_000) },
                "mainArrivals" to { core.mainArrivals(0) },
                "grantSelf" to { grant.grantSelf(Manifest.permission.WRITE_SECURE_SETTINGS) },
                "taskOnTop" to { core.taskOnTop(11) },
            )
        val failures =
            listOf(
                DeadObjectException("gone") to "the helper is gone",
                SecurityException("not the app") to "the helper threw java.lang.SecurityException: not the app",
                PrivilegedError.notImplemented("x") to
                    "the helper threw java.lang.UnsupportedOperationException: NOT_IMPLEMENTED",
            )
        val wrong = ArrayList<String>()
        for ((failure, says) in failures) {
            helper.fail = failure
            for ((name, call) in calls) {
                val thrown = assertThrows(HelperCallException::class.java) { call() }
                if (!thrown.message.orEmpty().startsWith("$name: $says") || thrown.cause !is Exception) {
                    wrong += "$name/${failure.javaClass.simpleName}: ${thrown.message}"
                }
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    private class MemoryStore : NonceStore {
        var slots = NonceSlots()

        override fun load(): NonceSlots = slots

        override fun save(slots: NonceSlots) {
            this.slots = slots
        }
    }

    @Test
    fun theSourceGivesTheConnectedHelperAndTellsOfChanges() {
        val build = AppBuild(versionCode = 10001, apkPath = "/data/app/~~a==/dev.phoneagent-b==/base.apk")
        val client = HelperClient(HandoffNonces(MemoryStore(), { 1_000L }, { 7 }), { build }) {}
        val source = ClientHelperSource(client)
        var changes = 0
        val subscription = source.onChange { changes++ }

        assertNull(source.current())
        val nonce = Nonces.random()
        assertTrue(client.arm(Nonces.sha256Hex(nonce), HandoffContract.SHELL_UID).getBoolean("accepted"))
        val helper = FakeHelper()
        val offer =
            HelperOffer(HandoffContract.SHELL_UID, FakeHelper.PID, true, nonce, build.apkPath, build.versionCode)
        client.offer(HandoffBundles.offer(helper, offer), HandoffContract.SHELL_UID, FakeHelper.PID)

        assertEquals(FakeHelper.PID, source.current()?.pid)
        assertEquals(1, changes)
        helper.die()
        assertNull(source.current())
        assertEquals(2, changes)
        subscription.close()
    }

    private companion object {
        /** A `TaskOnTop.state` that is not a [TopTaskState]. */
        const val OTHER_STATE = 9
    }
}
