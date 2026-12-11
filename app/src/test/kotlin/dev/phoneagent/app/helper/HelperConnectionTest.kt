package dev.phoneagent.app.helper

import dev.phoneagent.privileged.IPrivilegedCore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which [HelperCore]s are the same helper ([isSameHelper]): those over the same Binder. */
@RunWith(RobolectricTestRunner::class)
class HelperConnectionTest {
    @Test
    fun eachInterfaceOverTheHelpersBinderIsTheSameHelper() {
        // A helper that hands off again gives the same Binder; the app makes another interface over it.
        val binder = FakeHelper()
        val first = AidlHelperCore(binder, FakeHelper.PID)
        val again = AidlHelperCore(object : IPrivilegedCore by binder {}, FakeHelper.PID)

        assertEquals(listOf(true, true), listOf(first.isSameHelper(again), again.isSameHelper(first)))
    }

    @Test
    fun theHelpersBinderIsTheSameHelperWhateverPidItIsTakenWith() {
        // Which helper it is goes by its Binder alone; the pid the app has for it does not count.
        val binder = FakeHelper()
        val first = AidlHelperCore(binder, FakeHelper.PID)
        val otherPid = AidlHelperCore(binder, FakeHelper.PID + 1)

        assertEquals(listOf(true, true), listOf(first.isSameHelper(otherPid), otherPid.isSameHelper(first)))
    }

    @Test
    fun anotherBinderIsAnotherHelperAlsoWithTheSamePid() {
        val first = AidlHelperCore(FakeHelper(), FakeHelper.PID)
        val next = AidlHelperCore(FakeHelper(), FakeHelper.PID)

        assertEquals(
            listOf("next: false", "none: false", "itself: true"),
            listOf(
                "next: ${first.isSameHelper(next)}",
                "none: ${first.isSameHelper(null)}",
                "itself: ${first.isSameHelper(first)}",
            ),
        )
    }
}
