package dev.phoneagent.app.service

import android.app.Activity
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.PhoneAgentApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity

@RunWith(AndroidJUnit4::class)
class AppFrontTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val front by lazy { AppFront.of(app) }

    @Test
    fun anActivityIsSeenAlsoBeforeAnyoneAsks() {
        val activity = buildActivity(Activity::class.java).setup().get()
        assertEquals(FrontState(inFront = true, pauses = 0), AppFront.of(app).state.value)
        assertSame(activity, AppFront.of(app).activity)
    }

    @Test
    fun theAppIsInFrontWhileOneOfItsActivitiesIsResumed() {
        assertEquals(FrontState(inFront = false, pauses = 0), front.state.value)
        val first = buildActivity(Activity::class.java).setup()
        assertEquals(FrontState(inFront = true, pauses = 0), front.state.value)
        assertSame(first.get(), front.activity)

        first.pause()
        assertEquals(FrontState(inFront = false, pauses = 1), front.state.value)
        assertNull("nothing holds an activity the user left", front.activity)
        first.resume()
        assertEquals(FrontState(inFront = true, pauses = 1), front.state.value)
    }

    @Test
    fun goingFromOneActivityToAnotherTheAppStaysInFrontWhicheverComesFirst() {
        val first = buildActivity(Activity::class.java).setup()
        val second = buildActivity(Activity::class.java).setup()
        first.pause()
        assertEquals(FrontState(inFront = true, pauses = 1), front.state.value)
        assertSame(second.get(), front.activity)

        second.pause()
        first.resume()
        assertEquals(FrontState(inFront = true, pauses = 2), front.state.value)
        assertSame(first.get(), front.activity)
    }
}
