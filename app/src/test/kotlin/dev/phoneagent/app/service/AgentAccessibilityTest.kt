package dev.phoneagent.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Path
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.GestureAnswer
import dev.phoneagent.app.adapters.screen.PixelPoint
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.screen.Screenshot
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.screen.Stroke
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import org.xmlpull.v1.XmlPullParser

@RunWith(AndroidJUnit4::class)
class AgentAccessibilityTest {
    @After
    fun reset() {
        AgentAccessibility.host.value?.let(AgentAccessibility::detach)
    }

    @Test
    fun aLateDetachOfAnOldConnectionKeepsTheNewOne() {
        val old = FakeHost()
        val new = FakeHost()

        AgentAccessibility.attach(old)
        AgentAccessibility.attach(new)
        AgentAccessibility.detach(old)
        assertSame(new, AgentAccessibility.host.value)

        AgentAccessibility.detach(new)
        assertNull(AgentAccessibility.host.value)
    }
}

@RunWith(AndroidJUnit4::class)
class ServiceScreenHostTest {
    private val service = Robolectric.buildService(AgentAccessibilityService::class.java).create().get()
    private val host = ServiceScreenHost(service)

    @After
    fun close() {
        host.close()
    }

    private fun event(
        type: Int,
        displayId: Int,
        className: String? = "com.example.app.Main",
    ): AccessibilityEvent {
        val event = AccessibilityEvent(type)
        event.packageName = "com.example.app"
        event.className = className
        ReflectionHelpers.callInstanceMethod<Unit>(
            event,
            "setDisplayId",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, displayId),
        )
        return event
    }

    @Test
    fun readsTheWindowsOfTheRequestedDisplayOnly() {
        val window = AccessibilityWindowInfo()
        shadowOf(service).setWindowsOnDisplay(3, listOf(window))

        assertEquals(listOf(window), host.windowsOn(3))
        assertTrue(host.windowsOn(0).isEmpty())
        assertNull(host.displaySize(42))
    }

    @Test
    fun republishesEventsWithTheirDisplayAndTracksWindowStates() =
        runTest {
            val next = async(start = CoroutineStart.UNDISPATCHED) { host.events.first() }

            host.onEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, displayId = 2))
            host.onEvent(
                event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, displayId = 2, className = "android.app.Dialog"),
            )

            assertEquals(
                A11yEvent(2, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.example.app", "com.example.app.Main"),
                next.await(),
            )
            assertEquals(
                listOf("android.app.Dialog", "com.example.app.Main"),
                host.recentWindowStates(2).map { it.className },
            )
            assertTrue(host.recentWindowStates(0).isEmpty())
        }

    @Test
    fun eventsCarryTheirTimeAndTheUsersTapsOnTheMainDisplayAreKept() =
        runTest {
            val next = async(start = CoroutineStart.UNDISPATCHED) { host.events.first() }
            host.userTaps.recordUntil(5_000)

            host.onEvent(event(AccessibilityEvent.TYPE_VIEW_CLICKED, displayId = 0).apply { eventTime = 1_000 })
            host.onEvent(event(AccessibilityEvent.TYPE_VIEW_CLICKED, displayId = 2).apply { eventTime = 1_100 })
            val own =
                event(AccessibilityEvent.TYPE_VIEW_CLICKED, displayId = 0).apply {
                    packageName =
                        service.packageName
                }
            host.onEvent(own.apply { eventTime = 1_200 })
            host.onEvent(event(AccessibilityEvent.TYPE_VIEW_CLICKED, displayId = 0).apply { eventTime = 5_001 })

            assertEquals(1_000L, next.await().at)
            assertEquals(listOf(SpillJudge.Tap(1_000, "com.example.app")), host.userTaps.recent())
        }

    @Test
    fun theServiceIsToldOfTheUsersTapsAsWellAsOfChanges() {
        val config = service.resources.getXml(R.xml.agent_accessibility_service)
        var tag = config.next()
        while (tag != XmlPullParser.START_TAG) tag = config.next()
        val types = config.getAttributeIntValue(ANDROID_NS, "accessibilityEventTypes", 0)
        val taps =
            AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START

        assertEquals(taps, types and taps)
        val changes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        assertEquals("still told of window changes", changes, types and changes)
    }

    @Test
    fun keepsOnlyTheLatestWindowStates() {
        repeat(
            20,
        ) { host.onEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, displayId = 0, className = "c$it")) }

        assertEquals((19 downTo 12).map { "c$it" }, host.recentWindowStates(0).map { it.className })
    }

    @Test
    fun gesturesTargetTheirDisplayAndReportCompletion() =
        runTest {
            val stroke = Stroke(listOf(PixelPoint(10f, 20f), PixelPoint(30f, 40f)), startMs = 0, durationMs = 100)
            val result = async(start = CoroutineStart.UNDISPATCHED) { host.dispatchStrokes(4, listOf(stroke)) }

            val dispatch = shadowOf(service).gesturesDispatched.single()
            assertEquals(4, dispatch.description().displayId)
            val described = dispatch.description().getStroke(0)
            assertEquals(100, described.duration)
            assertTrue(described.path.let { !it.isEmpty && it !== Path() })
            dispatch.callback().onCompleted(dispatch.description())
            assertEquals(GestureAnswer.COMPLETED, result.await())
        }

    @Test
    fun aGestureTheSystemCancelsAfterTakingItIsToldFromOneItRefused() =
        runTest {
            val stroke = Stroke(listOf(PixelPoint(10f, 20f)), startMs = 0, durationMs = 50)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { host.dispatchStrokes(0, listOf(stroke)) }
            val dispatch = shadowOf(service).gesturesDispatched.single()
            dispatch.callback().onCancelled(dispatch.description())
            assertEquals(GestureAnswer.CANCELLED, cancelled.await())

            shadowOf(service).setCanDispatchGestures(false)
            assertEquals(GestureAnswer.REFUSED, host.dispatchStrokes(0, listOf(stroke)))
        }

    @Test
    fun aGestureNobodyWaitsForAnyMoreGoesOn() =
        runTest {
            val stroke = Stroke(listOf(PixelPoint(10f, 20f)), startMs = 0, durationMs = 50)

            assertNull(withTimeoutOrNull(1_000) { host.dispatchStrokes(0, listOf(stroke)) })
            val dispatch = shadowOf(service).gesturesDispatched.single()
            // Its answer comes after the wait: it is dropped, and no other gesture cancels this one.
            dispatch.callback().onCompleted(dispatch.description())
            assertEquals(1, shadowOf(service).gesturesDispatched.size)
        }

    @Test
    fun globalActionsGoToTheService() {
        host.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadowOf(service).globalActionsPerformed)
    }

    @Test
    fun screenshotFailuresAreMapped() {
        shadowOf(service).setTakeScreenshotErrorCode(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
        assertEquals(Screenshot.Secure, runBlocking { host.screenshot(0) })

        shadowOf(service).setTakeScreenshotErrorCode(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY)
        assertEquals(
            Screenshot.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY),
            runBlocking { host.screenshot(7) },
        )
    }

    @Test
    fun aClosedHostIsSilent() =
        runTest {
            host.close()
            host.onEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, displayId = 0))

            assertTrue(host.recentWindowStates(0).isEmpty())
            assertEquals(
                Screenshot.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR),
                host.screenshot(0),
            )
        }

    @Test
    fun theProbeWindowIsNeverShownOnTheMainDisplayNorOnAnUnknownOne() =
        runTest {
            val main = host.showProbeWindow(Display.DEFAULT_DISPLAY)
            val unknown = host.showProbeWindow(77)

            assertEquals(
                ProbeOverlay.Refused("display 0 is the main display; the probe never shows a window there"),
                main,
            )
            assertEquals(ProbeOverlay.Refused("display 77 is unknown"), unknown)
        }
}

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
