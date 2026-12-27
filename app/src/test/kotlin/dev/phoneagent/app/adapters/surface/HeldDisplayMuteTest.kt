package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MuteAnswer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** What [HeldDisplay] unmutes when the user takes a task that was moved back to it. */
@RunWith(AndroidJUnit4::class)
class HeldDisplayMuteTest {
    private val helper = FakeHelperCore()
    private val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))

    @Test
    fun aTaskTakenIsUnmutedForWhatWasMutedWhenItWasMovedBackAndWhatIsOnItNow() {
        held.muteMoved(7, listOf(PERMISSIONS, CHAT))
        held.mute(BROWSER)

        held.taken(7, listOf(BROWSER))

        assertEquals(emptyList<String>(), held.mutes())
        assertEquals(mapOf(PERMISSIONS to false, CHAT to false, BROWSER to false), helper.muted)
    }

    @Test
    fun aTaskTakenLeavesMutedWhatTheTasksStillHereUse() {
        // Task 9 is on top with MAIL, another task under it has CHAT.
        held.muteMoved(7, listOf(PERMISSIONS, CHAT, MAIL))
        helper.top[AGENT] = 9
        helper.packagesOf[9] = listOf(MAIL)
        helper.othersOn[AGENT] = setOf(CHAT)

        held.taken(7, listOf(CHAT))

        assertEquals(listOf(CHAT, MAIL), held.mutes())
        assertEquals(mapOf(PERMISSIONS to false, CHAT to true, MAIL to true), helper.muted)
        assertEquals("asked once", 1, helper.calls.count { it == "taskOnTop $AGENT" })
    }

    @Test
    fun aTaskTakenForgetsNothingWhileTheTasksHereCannotAllBeTold() {
        val got =
            listOf("unknown", "incomplete", "not answered").map { how ->
                val helper = FakeHelperCore()
                val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
                held.muteMoved(7, listOf(PERMISSIONS, CHAT))
                helper.top[AGENT] = 9
                when (how) {
                    "unknown" -> helper.unknownTop += AGENT
                    "incomplete" -> helper.incompleteOn += AGENT
                    else -> helper.onCall = { if (it == "taskOnTop $AGENT") helper.fail = "the helper is gone" }
                }

                held.taken(7, listOf(CHAT))
                val first = held.mutes()
                // The display can be told again, empty now: the task's record went with the first take.
                helper.unknownTop.clear()
                helper.incompleteOn.clear()
                helper.top.clear()
                helper.onCall = {}
                helper.fail = null
                held.taken(7, listOf(CHAT))
                "$how: muted $first, then ${held.mutes()}"
            }
        assertEquals(
            listOf(
                "unknown: muted [$PERMISSIONS, $CHAT], then [$PERMISSIONS]",
                "incomplete: muted [$PERMISSIONS, $CHAT], then [$PERMISSIONS]",
                "not answered: muted [$PERMISSIONS, $CHAT], then [$PERMISSIONS]",
            ),
            got,
        )
    }

    @Test
    fun anAppWhosePagesTheTaskClosedIsMutedOnlyWhenItWasBeforeOrATaskHereUsesIt() {
        // MAIL is muted, CHAT was and its unmute is not confirmed, the system dropped GAME's mute.
        held.mute(MAIL)
        held.mute(CHAT)
        helper.muteAnswer = { _, muted -> if (muted) MuteAnswer.IGNORED else MuteAnswer.UNCERTAIN }
        held.forget(CHAT)
        held.mute(GAME)
        helper.muteAnswer = { _, _ -> MuteAnswer.DONE }
        helper.top[AGENT] = 7
        helper.packagesOf[7] = listOf(BROWSER)
        helper.othersOn[AGENT] = setOf(VIDEO)
        helper.calls.clear()

        val closed = setOf(PERMISSIONS, MAIL, CHAT, GAME, VIDEO)
        held.muteMoved(7, listOf(PERMISSIONS, MAIL, BROWSER, CHAT, GAME, VIDEO), closed, base = BROWSER)

        assertEquals(
            "the open page's app first, before the helper is asked",
            listOf(
                "setAudioMuted $BROWSER true",
                "taskOnTop $AGENT",
                "setAudioMuted $MAIL true",
                "setAudioMuted $CHAT true",
                "setAudioMuted $GAME true",
                "setAudioMuted $VIDEO true",
            ),
            helper.calls,
        )
    }

    @Test
    fun aTaskTakenIsUnmutedForTheAppsMutedThoughItsPagesOfThemWereClosed() {
        // The task closed its pages of MAIL, muted before, and VIDEO, which another task here uses.
        held.mute(MAIL)
        helper.top[AGENT] = 7
        helper.packagesOf[7] = listOf(BROWSER)
        helper.othersOn[AGENT] = setOf(VIDEO)
        held.muteMoved(7, listOf(BROWSER, MAIL, VIDEO), closed = setOf(MAIL, VIDEO), base = BROWSER)
        assertEquals("muted", mapOf(MAIL to true, BROWSER to true, VIDEO to true), helper.muted)
        // The other task has ended since.
        helper.top.clear()

        held.taken(7, listOf(BROWSER))

        assertEquals(emptyList<String>(), held.mutes())
        assertEquals(mapOf(MAIL to false, BROWSER to false, VIDEO to false), helper.muted)
    }

    @Test
    fun anAppWhosePagesTheTaskClosedIsMutedTooWhileTheTasksHereCannotAllBeTold() {
        val hows = listOf("told", "unknown", "incomplete", "not answered", "no task", "without the task", "no base")
        val got =
            hows.map { how ->
                val helper = FakeHelperCore()
                val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
                helper.top[AGENT] = 7
                helper.packagesOf[7] = listOf(BROWSER)
                when (how) {
                    "unknown" -> helper.unknownTop += AGENT
                    "incomplete" -> helper.incompleteOn += AGENT
                    "no task" -> helper.top.clear()
                    "without the task" -> helper.packagesOf[7] = listOf(MAIL)
                }
                val base = BROWSER.takeUnless { how == "no base" }
                val lost = "taskOnTop $AGENT".takeIf { how == "not answered" }
                helper.onCall = { helper.fail = if (it == lost) "the helper threw" else null }

                held.muteMoved(7, listOf(BROWSER, PERMISSIONS), closed = setOf(PERMISSIONS), base = base)

                "$how: ${held.mutes()}"
            }
        val both = listOf(BROWSER, PERMISSIONS)
        assertEquals(
            listOf(
                "told: [$BROWSER]",
                "unknown: $both",
                "incomplete: $both",
                "not answered: $both",
                "no task: $both",
                "without the task: $both",
                "no base: $both",
            ),
            got,
        )
    }

    @Test
    fun anotherTaskTakenLeavesTheTaskMovedBackMuted() {
        held.muteMoved(7, listOf(PERMISSIONS, CHAT))

        held.taken(9, listOf(MAIL))

        assertEquals(listOf(PERMISSIONS, CHAT), held.mutes())
    }

    @Test
    fun aTaskTakenAgainUnmutesOnlyWhatIsOnItThen() {
        held.muteMoved(7, listOf(PERMISSIONS, CHAT))
        held.taken(7, listOf(CHAT))
        // Another task with the dialog on top is moved back.
        held.muteMoved(8, listOf(PERMISSIONS))

        held.taken(7, listOf(CHAT))

        assertEquals(listOf(PERMISSIONS), held.mutes())
    }

    @Test
    fun whatTheTasksWereMutedForIsForgottenWithTheUnmuteOfAll() {
        held.muteMoved(7, listOf(PERMISSIONS, CHAT))
        held.unmuteAll()
        held.muteMoved(8, listOf(PERMISSIONS))

        held.taken(7, listOf(CHAT))

        assertEquals(true, helper.muted[PERMISSIONS])
    }

    @Test
    fun anUnmuteTheHelperRefusedIsTriedAgainAtTheEnd() {
        held.muteMoved(7, listOf(PERMISSIONS, CHAT))
        helper.muteAnswer = { _, muted -> if (muted) MuteAnswer.DONE else MuteAnswer.UNCERTAIN }

        held.taken(7, listOf(CHAT))

        assertEquals(emptyList<String>(), held.mutes())
        assertEquals(listOf(PERMISSIONS, CHAT), held.maybeMuted())
    }

    @Test
    fun aMuteAnsweredUncertainMayHaveMuted() {
        // The helper may have written, whatever it last confirmed.
        held.mute(CHAT)
        held.forget(CHAT)
        helper.muteAnswer = { _, _ -> MuteAnswer.UNCERTAIN }

        held.mute(CHAT)
        held.mute(MAIL)

        assertEquals(listOf(CHAT, MAIL), held.mutes())
        assertEquals(listOf(CHAT, MAIL), held.maybeMuted())
    }

    @Test
    fun anUnmuteAnsweredUncertainLeavesWhatTheHelperLastConfirmed() {
        // One confirmed muted may still be muted, one confirmed unmuted stays unmuted.
        held.mute(CHAT)
        held.setAll(muted = false)
        held.mute(MAIL)
        helper.muteAnswer = { _, muted -> if (muted) MuteAnswer.DONE else MuteAnswer.UNCERTAIN }

        held.setAll(muted = false)

        assertEquals(listOf(MAIL), held.maybeMuted())
    }

    @Test
    fun eachAnswerToAMuteIsRecordedForWhatItSaysOfTheSound() {
        val got =
            MuteAnswer.entries.map { answer ->
                val heard = mutableListOf<String>()
                val helper = FakeHelperCore()
                val held =
                    HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue())) { pkg, state -> heard += "$pkg $state" }
                helper.muteAnswer = { _, _ -> answer }
                held.mute(CHAT)
                "$answer: sound ${held.sound}, maybe muted ${held.maybeMuted()}, " +
                    "muted for the task ${held.mutes()}, heard $heard"
            }
        assertEquals(
            listOf(
                "DONE: sound {$CHAT=MUTED}, maybe muted [$CHAT], muted for the task [$CHAT], heard [$CHAT MUTED]",
                "NOT_DONE: sound {}, maybe muted [], muted for the task [$CHAT], heard []",
                "IGNORED: sound {$CHAT=DROPPED}, maybe muted [], muted for the task [$CHAT], heard [$CHAT DROPPED]",
                "UNCERTAIN: sound {$CHAT=UNKNOWN}, maybe muted [$CHAT], " +
                    "muted for the task [$CHAT], heard [$CHAT UNKNOWN]",
            ),
            got,
        )
    }

    @Test
    fun aMuteNotDoneChangesNothingRecordedAndADroppedOneRecordsTheSoundOn() {
        // The helper read the mode back as it was before the mute: the sound is on, muted before or not.
        val got =
            listOf(MuteAnswer.NOT_DONE, MuteAnswer.IGNORED).map { answer ->
                val helper = FakeHelperCore()
                val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
                held.mute(CHAT)
                held.forget(CHAT)
                held.mute(MAIL)
                helper.muteAnswer = { _, _ -> answer }
                held.mute(CHAT)
                held.mute(MAIL)
                "$answer: sound ${held.sound}, maybe muted ${held.maybeMuted()}"
            }
        assertEquals(
            listOf(
                "NOT_DONE: sound {$CHAT=UNMUTED, $MAIL=MUTED}, maybe muted [$MAIL]",
                "IGNORED: sound {$CHAT=DROPPED, $MAIL=DROPPED}, maybe muted []",
            ),
            got,
        )
    }

    @Test
    fun anUnmuteIsRecordedOnlyWhenDone() {
        val got =
            MuteAnswer.entries.map { answer ->
                val helper = FakeHelperCore()
                val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
                held.mute(CHAT)
                helper.muteAnswer = { _, _ -> answer }
                held.forget(CHAT)
                "$answer: sound ${held.sound}, maybe muted ${held.maybeMuted()}"
            }
        assertEquals(
            listOf(
                "DONE: sound {$CHAT=UNMUTED}, maybe muted []",
                "NOT_DONE: sound {$CHAT=MUTED}, maybe muted [$CHAT]",
                "IGNORED: sound {$CHAT=MUTED}, maybe muted [$CHAT]",
                "UNCERTAIN: sound {$CHAT=MUTED}, maybe muted [$CHAT]",
            ),
            got,
        )
    }

    @Test
    fun anUnmuteNotAnsweredLeavesWhatWasRecordedAndAMuteNotAnsweredMayHaveMuted() {
        // An unmute never turns the sound off: whatever it was recorded as before stays.
        val before: Map<String, (FakeHelperCore, HeldDisplay) -> Unit> =
            mapOf(
                "muted" to { _, held -> held.mute(CHAT) },
                "mute uncertain" to { helper, held -> muteAnswered(helper, held, MuteAnswer.UNCERTAIN) },
                "mute dropped" to { helper, held -> muteAnswered(helper, held, MuteAnswer.IGNORED) },
                "mute not done" to { helper, held -> muteAnswered(helper, held, MuteAnswer.NOT_DONE) },
                "unmuted" to { _, held ->
                    held.mute(CHAT)
                    held.setAll(muted = false)
                },
            )
        val got =
            before.map { (recorded, setUp) ->
                val helper = FakeHelperCore()
                val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
                setUp(helper, held)
                helper.fail = "the helper is gone"
                held.forget(CHAT)
                held.mute(MAIL)
                "$recorded: sound ${held.sound}, maybe muted ${held.maybeMuted()}"
            }
        assertEquals(
            listOf(
                "muted: sound {$CHAT=MUTED, $MAIL=UNKNOWN}, maybe muted [$CHAT, $MAIL]",
                "mute uncertain: sound {$CHAT=UNKNOWN, $MAIL=UNKNOWN}, maybe muted [$CHAT, $MAIL]",
                "mute dropped: sound {$CHAT=DROPPED, $MAIL=UNKNOWN}, maybe muted [$MAIL]",
                "mute not done: sound {$MAIL=UNKNOWN}, maybe muted [$MAIL]",
                "unmuted: sound {$CHAT=UNMUTED, $MAIL=UNKNOWN}, maybe muted [$MAIL]",
            ),
            got,
        )
    }

    /** Mutes [CHAT] on [held] with [helper] answering [answer]. */
    private fun muteAnswered(
        helper: FakeHelperCore,
        held: HeldDisplay,
        answer: MuteAnswer,
    ) {
        helper.muteAnswer = { _, _ -> answer }
        held.mute(CHAT)
    }

    private companion object {
        const val AGENT = 11
        const val CHAT = "com.chat"
        const val MAIL = "com.mail"
        const val BROWSER = "com.android.chrome"
        const val GAME = "com.game"
        const val VIDEO = "com.video"
        const val PERMISSIONS = "com.google.android.permissioncontroller"
    }
}
