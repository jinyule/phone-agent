package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import kotlin.time.Duration.Companion.seconds

/** The default late-read deadline of [ScreenTimings]. */
private const val DEADLINE_MS = 12_000L

/** How long the blocked query of the extra read takes, well past the deadline. */
private const val BLOCKED_MS = 15_000L

/**
 * Tells [NameQueryShadow.seen] of each child query (by the child's view id) and of each query of
 * the nodes labelling a node (by the first label's view id), as it returns.
 */
@Implements(AccessibilityNodeInfo::class)
class NameQueryShadow : ShadowAccessibilityNodeInfo() {
    @Implementation
    override fun getChild(index: Int): AccessibilityNodeInfo? =
        super.getChild(index)?.also { seen("child", it.viewIdResourceName) }

    @Implementation
    override fun getLabeledBy(): AccessibilityNodeInfo? =
        super.getLabeledBy().also { seen("label", it?.viewIdResourceName) }

    /** The node [setLabeledBy] set, as the list API 36 gives (Robolectric keeps the two apart). */
    @Implementation
    override fun getLabeledByList(): List<AccessibilityNodeInfo> =
        listOfNotNull(super.getLabeledBy()).also { seen("label", it.firstOrNull()?.viewIdResourceName) }

    companion object {
        /** Called with the kind of query and the view id it is about, as the query returns. */
        var seen: (kind: String, viewId: String?) -> Unit = { _, _ -> }
    }
}

/**
 * An extra read given up at its deadline makes no more blocking calls once the call it was in
 * returns, those made to name an element included: the child queries that give a clickable
 * container without a label of its own the text of its descendants, and the query of the node
 * labelling a text field without a description, whether the read was blocked in the query right
 * before them (the one that returns the container or the field; for the label, before API 36
 * too) or in one of them (which is then made once). A read that is not given up queries a field's
 * label once and names the field by it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(shadows = [NameQueryShadow::class])
class LateReadNameQueryTest {
    private val host = FakeHost()
    private val close = button("Close", Rect(0, 200, 1000, 300))

    /** Completed once the blocked query returned. */
    private val returned = CompletableDeferred<Unit>()

    /** Whether the blocked query returned. */
    private var unblocked = false

    /** The queries made by the read after the blocked one returned, as `kind viewId`. */
    private val queriesAfter = mutableListOf<String>()

    @After
    fun forget() {
        NameQueryShadow.seen = { _, _ -> }
    }

    /**
     * A click sends its own event at once and a windows change 500 ms later; from then on, the
     * first query of [kind] about [viewId] blocks for [BLOCKED_MS], and every query after it is
     * recorded in [queriesAfter].
     */
    private fun TestScope.clickBlocks(
        kind: String,
        viewId: String,
    ) {
        close.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                launch {
                    host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_VIEW_CLICKED, APP, null, 1))
                    delay(500)
                    NameQueryShadow.seen = { k, id ->
                        if (unblocked) {
                            queriesAfter += "$k $id"
                        } else if (k == kind && id == viewId) {
                            testScheduler.advanceTimeBy(BLOCKED_MS)
                            unblocked = true
                            returned.complete(Unit)
                        }
                    }
                    host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 1))
                }
            }
            true
        }
    }

    private suspend fun TestScope.tapCloseAndWait(
        port: AndroidScreen,
        top: ScreenSnapshot,
    ) {
        try {
            val start = currentTime
            val outcome =
                port.act(
                    UiAction.Tap(Target.Ref(top.elements.single { it.name == "Close" }.ref)),
                    top.id,
                    judged = top.id,
                )
            assertEquals("the deadline, not the blocked query", DEADLINE_MS, currentTime - start)
            assertEquals("the first read back", SnapshotId("s3"), outcome.after?.id)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
        } finally {
            port.close()
        }
    }

    /** A clickable container without a label of its own, named by its two texts, in a page with [close]. */
    private fun showAContainer() {
        val container =
            node("android.widget.LinearLayout", Rect(0, 500, 1000, 700)) {
                isClickable = true
                viewIdResourceName = "$APP:id/row"
            }.with(
                node("android.widget.TextView", Rect(0, 500, 1000, 600)) {
                    text = "First label"
                    viewIdResourceName = "$APP:id/first_label"
                },
                node("android.widget.TextView", Rect(0, 600, 1000, 700)) {
                    text = "Second label"
                    viewIdResourceName = "$APP:id/second_label"
                },
            )
        host.show(close, container)
    }

    @Test
    fun aReadGivenUpWhileItNamesAContainerQueriesNoOtherChildOnceItsQueryReturns() =
        runTest(timeout = 10.seconds) {
            showAContainer()
            val port = mainPort(host)
            val top = port.snapshot()
            assertEquals("named by its children", 1, top.elements.count { it.name == "First label Second label" })
            clickBlocks("child", "$APP:id/first_label")

            tapCloseAndWait(port, top)

            assertEquals("queries after the blocked one", emptyList<String>(), queriesAfter)
        }

    @Test
    fun aReadGivenUpRightBeforeItNamesAContainerDoesNotQueryItsFirstChild() =
        runTest(timeout = 10.seconds) {
            showAContainer()
            val port = mainPort(host)
            val top = port.snapshot()
            assertEquals("named by its children", 1, top.elements.count { it.name == "First label Second label" })
            // The walk's query that returns the container itself.
            clickBlocks("child", "$APP:id/row")

            tapCloseAndWait(port, top)

            assertEquals("queries after the blocked one", emptyList<String>(), queriesAfter)
        }

    /** A text field without a description, labelled by a text, in a page with [close]. */
    private fun showALabelledField() {
        val label =
            node("android.widget.TextView", Rect(0, 400, 1000, 500)) {
                text = "Network name"
                viewIdResourceName = "$APP:id/name_label"
            }
        val field =
            node("android.widget.EditText", Rect(0, 500, 1000, 600)) {
                isEditable = true
                viewIdResourceName = "$APP:id/name_field"
            }
        shadowOf(field).setLabeledBy(label)
        host.show(close, label, field)
    }

    @Test
    fun aReadGivenUpRightBeforeItNamesAFieldByItsLabelDoesNotQueryTheLabel() =
        runTest(timeout = 10.seconds) {
            showALabelledField()
            val port = mainPort(host)
            val top = port.snapshot()
            assertEquals("named by its label", 1, top.elements.count { it.name == "Network name" && it.value != null })
            clickBlocks("child", "$APP:id/name_field")

            tapCloseAndWait(port, top)

            assertEquals("queries after the blocked one", emptyList<String>(), queriesAfter)
        }

    @Test
    fun aReadGivenUpWhileItNamesAFieldByItsLabelMakesNoOtherQueryOnceItReturns() =
        runTest(timeout = 10.seconds) {
            showALabelledField()
            val port = mainPort(host)
            val top = port.snapshot()
            assertEquals("named by its label", 1, top.elements.count { it.name == "Network name" && it.value != null })
            clickBlocks("label", "$APP:id/name_label")

            tapCloseAndWait(port, top)

            assertEquals("queries after the blocked one", emptyList<String>(), queriesAfter)
        }

    @Test
    @Config(sdk = [33])
    fun beforeApi36AReadGivenUpRightBeforeItNamesAFieldByItsLabelDoesNotQueryTheLabel() =
        runTest(timeout = 10.seconds) {
            showALabelledField()
            val port = mainPort(host)
            val top = port.snapshot()
            assertEquals("named by its label", 1, top.elements.count { it.name == "Network name" && it.value != null })
            clickBlocks("child", "$APP:id/name_field")

            tapCloseAndWait(port, top)

            assertEquals("queries after the blocked one", emptyList<String>(), queriesAfter)
        }

    @Test
    @Config(sdk = [30, 36])
    fun aReadThatIsNotGivenUpQueriesAFieldsLabelOnceAndNamesTheFieldByIt() =
        runTest(timeout = 10.seconds) {
            showALabelledField()
            val labels = mutableListOf<String?>()
            NameQueryShadow.seen = { kind, viewId -> if (kind == "label") labels += viewId }
            val port = mainPort(host)
            try {
                val field = port.snapshot().elements.single { it.value != null }

                assertEquals("the label's text, as the read shows it", "Network name", field.name)
                assertEquals("label queries in one read", listOf<String?>("$APP:id/name_label"), labels)
            } finally {
                port.close()
            }
        }
}
