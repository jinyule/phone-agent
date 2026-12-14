package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A snapshot gives a digest of the whole text of each name and value the port cut
 * ([ScreenSnapshot.cut]), by the refs it shows, under the port's own key; and the windows the read
 * walked in part ([ScreenSnapshot.partialWindows]).
 */
@RunWith(AndroidJUnit4::class)
class CutTextReadTest {
    private val host = FakeHost()
    private val key = TextDigests(ByteArray(32) { 7 })

    /** A port on [host]'s main display, digesting with [key]. */
    @OptIn(ExperimentalCoroutinesApi::class) // TestCoroutineScheduler.timeSource
    private fun TestScope.keyed(): AndroidScreen =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { host },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options =
                AndroidScreen.Options(
                    io = StandardTestDispatcher(testScheduler),
                    clock = testScheduler.timeSource,
                    digests = key,
                ),
        )

    /** [text] as the port shows a name or value it cut: its first 500 characters and an ellipsis. */
    private fun shown(text: String): String = text.take(500) + "…"

    /** A text of 520 characters, ending with [tail]. */
    private fun long(tail: String = "结尾"): String = "测".repeat(520 - tail.length) + tail

    private fun label(
        said: String,
        top: Int = 100,
    ): AccessibilityNodeInfo = node("android.widget.TextView", Rect(100, top, 900, top + 70)) { text = said }

    private fun field(
        said: String,
        description: String? = null,
        password: Boolean = false,
    ): AccessibilityNodeInfo =
        node("android.widget.EditText", Rect(100, 900, 900, 1000)) {
            text = said
            contentDescription = description
            isEditable = true
            isFocused = true
            isPassword = password
        }

    private fun ScreenSnapshot.refOf(predicate: (UiElement) -> Boolean) = elements.single(predicate).ref

    @Test
    fun aNameOrValueTheReadCutsHasTheDigestOfItsWholeTextAndOneItDoesNotCutHasNone() =
        runTest {
            val port = keyed()
            host.show(label(long()), label("短的标题", top = 300), field(long("草稿尾")))
            val shot = port.snapshot()
            val title = shot.refOf { it.name == shown(long()) }
            val draft = shot.refOf { it.value == shown(long("草稿尾")) }
            assertEquals(520, long().length)
            assertEquals(
                mapOf(title to CutText(name = key.of(long())), draft to CutText(value = key.of(long("草稿尾")))),
                shot.cut,
            )
        }

    @Test
    fun textsThatDifferOnlyPastTheCutDigestApartAndEqualOnesAlike() =
        runTest {
            val port = mainPort(host)
            host.show(field(long("甲")))
            val first = port.snapshot()
            host.show(field(long("乙")))
            val other = port.snapshot()
            host.show(field(long("甲")))
            val again = port.snapshot()
            assertEquals(first.elements.map { it.value }, other.elements.map { it.value })
            assertNotEquals(first.cut.values.single(), other.cut.values.single())
            assertEquals(first.cut.values.single(), again.cut.values.single())
        }

    @Test
    fun twoPortsDigestTheSameTextApart() =
        runTest {
            host.show(field(long()))
            val one =
                mainPort(host)
                    .snapshot()
                    .cut.values
                    .single()
            val two =
                mainPort(host)
                    .snapshot()
                    .cut.values
                    .single()
            assertNotEquals(one, two)
        }

    @Test
    fun aFieldsWholeNameIsDigestedAPasswordsTextAndABorrowedNameAreNot() =
        runTest {
            val port = keyed()
            val row =
                node("android.widget.FrameLayout", Rect(0, 400, 1000, 600)) { isClickable = true }
                    .with(*(0 until 4).map { label("第 $it 段说明文字".repeat(4), top = 410 + it * 40) }.toTypedArray())
            host.show(
                row,
                field("", description = long("名字")),
                field(long(), password = true).apply {
                    setBoundsInScreen(Rect(100, 1100, 900, 1200))
                },
            )
            val shot = port.snapshot(SnapshotOptions(detail = SnapshotDetail.FULL))
            val named = shot.refOf { it.name == shown(long("名字")) }
            assertTrue(shot.elements.any { it.name.orEmpty().endsWith("…") && it.name != shown(long("名字")) })
            assertEquals(mapOf(named to CutText(name = key.of(long("名字")))), shot.cut)
        }

    @Test
    @Config(shadows = [NameQueryShadow::class]) // the label API 36 reads (labeledByList)
    fun aFieldNamedByALabelNodeHasTheDigestOfTheLabelsWholeText() =
        runTest {
            val port = keyed()

            suspend fun labelled(tail: String): ScreenSnapshot {
                val name = label(long(tail), top = 700)
                val input = field("同一份测试草稿")
                shadowOf(input).setLabeledBy(name)
                host.show(name, input)
                return port.snapshot()
            }
            val names =
                listOf("甲", "乙").map { tail ->
                    val shot = labelled(tail)
                    shot.cut[shot.refOf { it.role == ElementRole.INPUT }]?.name
                }
            assertEquals(listOf(key.of(long("甲")), key.of(long("乙"))), names)
        }

    @Test
    fun theDigestsGoByTheRefsShownAtEachDetailAsTheyAreCarried() =
        runTest {
            for (detail in SnapshotDetail.entries) {
                val port = keyed()
                host.show(label(long()), field(long("草稿尾")))
                port.snapshot(SnapshotOptions(detail = detail))
                host.show(label("新来的一行", top = 20), label(long()), field(long("草稿尾")))
                val shot = port.snapshot(SnapshotOptions(detail = detail))
                val title = shot.refOf { it.name == shown(long()) }
                val draft = shot.refOf { it.value == shown(long("草稿尾")) }
                val expected =
                    mapOf(
                        title to CutText(name = key.of(long())),
                        draft to CutText(value = key.of(long("草稿尾"))),
                    )
                assertEquals("$detail", expected, shot.cut)
            }
        }

    @Test
    fun aWindowReadTooDeepIsReadInPartAndOneReadWholeIsNot() =
        runTest {
            fun chain(depth: Int): AccessibilityNodeInfo {
                var top = label("最深处的文字", top = 900)
                repeat(depth - 1) { top = node("android.widget.FrameLayout", Rect(0, 800, 1000, 1100)).with(top) }
                return top
            }
            val deep =
                window(
                    node("android.widget.FrameLayout", GEOMETRY.pixels).with(chain(ScreenReader.MAX_DEPTH + 1)),
                    id = 1,
                    layer = 1,
                )
            val whole =
                window(
                    node("android.widget.FrameLayout", GEOMETRY.pixels, "com.example.other").with(chain(3)),
                    id = 2,
                    layer = 0,
                )
            host.windows = mapOf(0 to listOf(deep, whole))
            assertEquals(setOf(1), mainPort(host).snapshot().partialWindows)
            host.windows = mapOf(0 to listOf(whole))
            assertEquals(emptySet<Int>(), mainPort(host).snapshot().partialWindows)
        }

    @Test
    fun aWindowTheNodeBudgetRanOutInIsReadInPart() =
        runTest {
            val root = node("android.widget.FrameLayout", GEOMETRY.pixels)
            repeat(ScreenReader.MAX_NODES + 10) {
                root.with(
                    node("android.widget.TextView", Rect(0, 0, 500, 100)) {
                        text =
                            "Item"
                    },
                )
            }
            host.windows = mapOf(0 to listOf(window(root, id = 3)))
            assertEquals(setOf(3), mainPort(host).snapshot().partialWindows)
        }
}
