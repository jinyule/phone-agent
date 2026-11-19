package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.helper.FakeHelperCore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** What [HeldDisplay] unmutes when the user takes a task that was moved back to it (WP14 C r2, S2). */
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
        helper.muteAnswer = { _, muted -> muted }

        held.taken(7, listOf(CHAT))

        assertEquals(emptyList<String>(), held.mutes())
        assertEquals(listOf(PERMISSIONS, CHAT), held.maybeMuted())
    }

    @Test
    fun aMuteAnsweredFalseMayHaveMuted() {
        // WP14 D PR1 r1 B2: the helper may have written before its command failed, whatever the
        // helper last confirmed.
        held.mute(CHAT)
        held.forget(CHAT)
        helper.muteAnswer = { _, _ -> false }

        held.mute(CHAT)
        held.mute(MAIL)

        assertEquals(listOf(CHAT, MAIL), held.mutes())
        assertEquals(listOf(CHAT, MAIL), held.maybeMuted())
    }

    @Test
    fun anUnmuteAnsweredFalseLeavesWhatTheHelperLastConfirmed() {
        // WP14 r2 N-2: one confirmed muted may still be muted, one confirmed unmuted stays unmuted.
        held.mute(CHAT)
        held.setAll(muted = false)
        held.mute(MAIL)
        helper.muteAnswer = { _, muted -> muted }

        held.setAll(muted = false)

        assertEquals(listOf(MAIL), held.maybeMuted())
    }

    private companion object {
        const val AGENT = 11
        const val CHAT = "com.chat"
        const val MAIL = "com.mail"
        const val BROWSER = "com.android.chrome"
        const val PERMISSIONS = "com.google.android.permissioncontroller"
    }
}
