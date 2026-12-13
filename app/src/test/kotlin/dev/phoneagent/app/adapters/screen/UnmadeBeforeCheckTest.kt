package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Direction
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.testing.PortTexts.SAMPLED_SLOWER
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

/**
 * What the port knows before an action is judged again on its read ends the action there: the
 * read is not registered, the check not asked, nothing done, and the action ends as it did when
 * these were looked at after the check. A swipe on a display that now takes touches otherwise, or
 * samples gestures more slowly; BACK, HOME, ENTER and a scroll without a target that would act on
 * this app. A swipe is looked at again once its check answered: a display that changed how it
 * takes touches or samples them while the check ran ends it as well, nothing done.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [FocusShadow::class])
class UnmadeBeforeCheckTest {
    private val then = TouchSurface(GEOMETRY.width, GEOMETRY.height, 8, 400)
    private val host = FakeHost()

    /** How the display takes touches, as the host says now. */
    private var touch: TouchSurface? = then

    /** How often the main display samples a gesture, as the host says now. */
    private var sampleMs: Int? = null

    private val reading: ScreenHost =
        object : ScreenHost by host {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface? = touch

            override fun gestureSampleMs(displayId: Int): Int? = sampleMs
        }

    private val ownField =
        node("android.widget.EditText", Rect(0, 200, 1000, 300), pkg = OWN) {
            isEditable = true
            isFocused = true
            addAction(AccessibilityAction.ACTION_IME_ENTER)
        }

    @After
    fun noFocus() {
        FocusShadow.focused = null
    }

    @OptIn(ExperimentalCoroutinesApi::class) // TestCoroutineScheduler.timeSource
    private fun TestScope.port(): AndroidScreen =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { reading },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options =
                AndroidScreen.Options(
                    io = StandardTestDispatcher(testScheduler),
                    clock = testScheduler.timeSource,
                ),
        )

    /**
     * [action] planned and judged on the first screen of a fresh port, after [meanwhile], its check
     * doing [whileChecked] before it lets the action through: its status, how often its check was
     * asked, what reached the device, the id of the screen read after it (none when it has none)
     * and of the next screen read, and the diff given with the screen after: the screen it is
     * against and whether it is empty (none when there is no diff).
     */
    private suspend fun TestScope.ended(
        action: UiAction,
        whileChecked: () -> Unit = {},
        meanwhile: () -> Unit = {},
    ): String {
        touch = then
        sampleMs = null
        host.gestures.clear()
        host.globalActions.clear()
        val port = port()
        val judged = port.snapshot(SnapshotOptions())
        meanwhile()
        var asked = 0
        val outcome =
            port.act(action, judged.id, judged.id) {
                asked++
                whileChecked()
                true
            }
        val done = host.gestures.size + host.globalActions.size + ownField.log.actions.size
        val next = port.snapshot(SnapshotOptions()).id.value
        val diff = outcome.diff?.let { "${it.base.value} ${if (it.isEmpty) "empty" else "not empty"}" }
        return "${outcome.status} asked $asked done $done after ${outcome.after?.id?.value} next $next diff $diff"
    }

    @Test
    fun aSwipeOnADisplayThatChangedHowItTakesTouchesOrSamplesThemIsEndedBeforeItsCheck() =
        runTest(timeout = 60.seconds) {
            host.show(node("android.widget.TextView", Rect(0, 1500, 1000, 1600)) { text = "below" })
            val swipe = UiAction.Swipe(Target.Point(500, 300), Target.Point(500, 100), 300)

            val cells =
                mapOf(
                    "slop" to ended(swipe) { touch = then.copy(touchSlopPx = 16) },
                    "sample" to ended(swipe) { sampleMs = 100 },
                )

            val slower = ActionOutcome.Status.Failed(SAMPLED_SLOWER)
            assertEquals(
                mapOf(
                    "slop" to
                        "${ActionOutcome.Status.StaleRef(
                            StaleReason.MOVED,
                        )} asked 0 done 0 after null next s2 diff null",
                    "sample" to "$slower asked 0 done 0 after s2 next s3 diff s1 empty",
                ),
                cells,
            )
        }

    @Test
    fun aSwipeOnADisplayThatChangesWhileItIsCheckedIsLookedAtAgainBeforeItIsMade() =
        runTest(timeout = 60.seconds) {
            host.show(node("android.widget.TextView", Rect(0, 1500, 1000, 1600)) { text = "below" })
            val swipe = UiAction.Swipe(Target.Point(500, 300), Target.Point(500, 100), 300)

            val cells =
                mapOf(
                    "sample" to ended(swipe, whileChecked = { sampleMs = 100 }),
                    "slop" to ended(swipe, whileChecked = { touch = then.copy(touchSlopPx = 16) }),
                    "same" to ended(swipe),
                )

            val slower = ActionOutcome.Status.Failed(SAMPLED_SLOWER)
            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED)
            assertEquals(
                mapOf(
                    "sample" to "$slower asked 1 done 0",
                    "slop" to "$moved asked 1 done 0",
                    "same" to "${ActionOutcome.Status.Ok} asked 1 done 1",
                ),
                cells.mapValues { it.value.substringBefore(" after") },
            )
            assertEquals(
                "its diff, against the planned screen",
                "s1 empty",
                cells.getValue("sample").substringAfter(" diff "),
            )
        }

    @Test
    fun keysAndAScrollThatWouldActOnThisAppAreRefusedBeforeTheirCheck() =
        runTest(timeout = 60.seconds) {
            FocusShadow.focused = ownField
            host.show(ownField, pkg = OWN)

            val cells =
                listOf(
                    UiAction.Key(SystemKey.BACK),
                    UiAction.Key(SystemKey.HOME),
                    UiAction.Key(SystemKey.ENTER),
                    UiAction.Scroll(null, Direction.DOWN),
                ).associateWith { ended(it) }

            val refused = "${Outcomes.OWN_UI.status} asked 0 done 0 after null next s2 diff null"
            assertEquals(cells.mapValues { refused }, cells)
        }

    @Test
    fun anEnterWhoseFieldTurnsOutToBeThisAppsOnceCheckedIsRefusedThen() =
        runTest(timeout = 60.seconds) {
            // This app's field above another app's: the read finds it focused, the port's look
            // before the check finds the other app's, and focus is back on this app's once checked.
            val theirs =
                node("android.widget.EditText", Rect(0, 1200, 1000, 1300)) {
                    isEditable = true
                    addAction(AccessibilityAction.ACTION_IME_ENTER)
                }
            val own =
                window(node("android.widget.FrameLayout", Rect(0, 0, 1000, 400), OWN).with(ownField), id = 2, layer = 5)
            host.show(theirs, extra = listOf(own))
            val port = port()
            val judged = port.snapshot(SnapshotOptions())
            FocusShadow.focused = theirs
            var asked = 0

            val outcome =
                port.act(UiAction.Key(SystemKey.ENTER), judged.id, judged.id) {
                    asked++
                    FocusShadow.focused = ownField
                    true
                }

            assertEquals(Outcomes.OWN_UI.status, outcome.status)
            assertEquals(1, asked)
            assertEquals(emptyList<Int>(), ownField.log.ids + theirs.log.ids)
        }
}
