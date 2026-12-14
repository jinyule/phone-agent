package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenReaderTest {
    private fun settingsTree(): AccessibilityNodeInfo {
        val title = node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Settings" }
        val search =
            node("android.widget.EditText", Rect(0, 200, 1000, 300)) {
                isEditable = true
                isFocusable = true
                isClickable = true
                text = "Search settings"
                hintText = "Search settings"
                isShowingHintText = true
                viewIdResourceName = "com.example.app:id/search"
            }
        val rowLabel = node("android.widget.TextView", Rect(100, 400, 900, 450)) { text = "Network & internet" }
        val rowSummary = node("android.widget.TextView", Rect(100, 450, 900, 500)) { text = "Wi-Fi, mobile" }
        val row =
            node("android.widget.LinearLayout", Rect(0, 400, 1000, 500)) { isClickable = true }
                .with(rowLabel, rowSummary)
        val toggle =
            node("android.widget.Switch", Rect(800, 500, 1000, 600)) {
                isCheckable = true
                isClickable = true
                checked = AccessibilityNodeInfo.CHECKED_STATE_TRUE
                contentDescription = "Airplane mode"
            }
        val hidden = node("android.widget.TextView", Rect(0, 600, 1000, 700)) { text = "Hidden" }
        hidden.isVisibleToUser = false
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 400, 1000, 1800)) { isScrollable = true }
                .with(row, toggle, hidden)
        val password =
            node("android.widget.EditText", Rect(0, 1800, 1000, 1900)) {
                isEditable = true
                isPassword = true
                text = "••••"
                contentDescription = "PIN"
            }
        return node("android.widget.FrameLayout", GEOMETRY.pixels).with(title, search, list, password)
    }

    private fun read(vararg windows: AccessibilityWindowInfo = arrayOf(window(settingsTree(), id = 7))): TreeRead =
        ScreenReader.read(windows.toList(), GEOMETRY, OWN)

    /** What [detail] shows of [windows], with the read's own refs. */
    private fun shown(
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
        vararg windows: AccessibilityWindowInfo = arrayOf(window(settingsTree(), id = 7)),
    ): List<UiElement> = read(*windows).provisional(detail)

    private fun TreeRead.named(name: String): UiElement = elements.map { it.element }.single { it.name == name }

    private fun List<UiElement>.named(name: String): UiElement = single { it.name == name }

    @Test
    fun turnsTheTreeIntoElementsInReadingOrder() {
        val elements = shown()

        assertEquals(
            listOf("Settings", null, null, "Network & internet Wi-Fi, mobile", "Network & internet", "Wi-Fi, mobile"),
            elements.take(6).map { it.name },
        )
        val all = read().elements.map { it.element }
        assertEquals(all.indices.map { "e${it + 1}" }, all.map { it.ref.value })
        assertTrue(all.all { it.window == 7 })
    }

    @Test
    fun readsRolesNamesValuesAndStates() {
        val read = shown()
        val search = read.single { it.role == ElementRole.INPUT && !it.secret }

        // The hint is shown as text: the field is empty and the hint goes to `hint`, not `value`.
        assertEquals("", search.value)
        assertEquals("Search settings", search.hint)
        assertEquals("search", search.resourceId)
        assertEquals(setOf(ElementState.CLICKABLE, ElementState.EDITABLE), search.states)

        val row = read.named("Network & internet Wi-Fi, mobile")
        assertEquals(ElementRole.BUTTON, row.role)

        val toggle = read.named("Airplane mode")
        assertEquals(ElementRole.SWITCH, toggle.role)
        assertTrue(ElementState.CHECKED in toggle.states)

        val list = read.single { it.role == ElementRole.LIST }
        assertEquals(setOf(ElementState.SCROLLABLE), list.states)
        assertEquals(list.ref, row.parent)
        assertEquals(list.ref, toggle.parent)
    }

    @Test
    fun passwordFieldsCarryOnlyTheSecretFlag() {
        val pin = read().named("PIN")

        assertTrue(pin.secret)
        assertNull(pin.value)
        assertEquals(ElementRole.INPUT, pin.role)
    }

    @Test
    fun normalizesBoundsToTheGrid() {
        val read = read()

        assertEquals(Bounds(0, 50, 999, 99), read.named("Settings").bounds)
        assertEquals(Bounds(800, 250, 999, 299), read.named("Airplane mode").bounds)
        assertEquals(Rect(800, 500, 1000, 600), read.elements.single { it.element.name == "Airplane mode" }.pixels)
    }

    @Test
    fun skipsInvisibleNodes() {
        assertTrue(read().elements.none { it.element.name == "Hidden" })
    }

    @Test
    fun briefDropsUnnamedLayoutsThatFullKeeps() {
        val brief = shown(SnapshotDetail.BRIEF)
        val full = shown(SnapshotDetail.FULL)

        assertFalse(brief.any { it.role == ElementRole.CONTAINER })
        assertTrue(full.any { it.role == ElementRole.CONTAINER && it.bounds == Bounds(0, 0, 999, 999) })
    }

    @Test
    fun eachShownElementHangsUnderTheNearestShownElementAbove() {
        val brief = shown(SnapshotDetail.BRIEF)
        val full = shown(SnapshotDetail.FULL)
        val root = full.single { it.role == ElementRole.CONTAINER && it.bounds == Bounds(0, 0, 999, 999) }

        assertEquals(root.ref, full.named("Settings").parent)
        assertNull("the root is not shown in BRIEF", brief.named("Settings").parent)
        assertEquals(full.named("Settings").ref, brief.named("Settings").ref)
    }

    @Test
    fun keepsLargeUnlabelledLeavesSoQualityCanSeeThem() {
        val canvas = node("android.view.View", Rect(0, 200, 1000, 1200))
        val icon = node("android.view.View", Rect(0, 1200, 50, 1250))
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels).with(canvas, icon)

        val elements = shown(SnapshotDetail.BRIEF, window(root))

        assertEquals(listOf(Bounds(0, 100, 999, 599)), elements.map { it.bounds })
        assertEquals(ElementRole.OTHER, elements.single().role)
    }

    @Test
    fun keepsTheOutermostOfNestedViewsWithTheSameText() {
        val inner = node("android.widget.TextView", Rect(0, 0, 500, 100)) { text = "OK" }
        val outer = node("android.widget.FrameLayout", Rect(0, 0, 500, 100)) { text = "OK" }.with(inner)

        val elements = read(window(outer)).elements

        assertEquals(1, elements.size)
        assertEquals("android.widget.FrameLayout", elements.single().node.className)
    }

    /**
     * Views of [outer] nested around one of [inner], both "Delete" buttons in the same box, as the
     * read keeps them: their view ids.
     */
    private fun twinsKept(
        outer: AccessibilityNodeInfo.() -> Unit,
        inner: AccessibilityNodeInfo.() -> Unit,
    ): List<String?> {
        val box = Rect(0, 200, 1000, 300)
        val twin = { id: String, setup: AccessibilityNodeInfo.() -> Unit ->
            node("android.widget.Button", box) {
                text = "Delete"
                viewIdResourceName = "$APP:id/$id"
                setup()
            }
        }
        return read(window(twin("outer", outer).with(twin("inner", inner)))).elements.map { it.element.resourceId }
    }

    @Test
    fun keepsBothOfNestedViewsAlikeButForWhetherTheyTakeClicks() {
        // Both take long clicks, so both react to the user; only the outer one takes clicks.
        val kept =
            twinsKept(
                outer = {
                    isClickable = true
                    isLongClickable = true
                },
                inner = { isLongClickable = true },
            )

        assertEquals(listOf("outer", "inner"), kept)
    }

    @Test
    fun keepsBothOfNestedViewsAlikeButForWhetherTheyTakeLongClicks() {
        val kept =
            twinsKept(
                outer = { isClickable = true },
                inner = {
                    isClickable = true
                    isLongClickable = true
                },
            )

        assertEquals(listOf("outer", "inner"), kept)
    }

    @Test
    fun keepsBothOfNestedViewsAlikeButForWhetherTheyAreEnabled() {
        val kept =
            twinsKept(
                outer = {
                    isClickable = true
                    isEnabled = false
                },
                inner = { isClickable = true },
            )

        assertEquals(listOf("outer", "inner"), kept)
    }

    @Test
    fun keepsTheOutermostOfNestedViewsThatDifferOnlyInFocusOrSelection() {
        // States that come and go as the user acts do not tell twins apart: refs would come and go with them.
        val kept =
            twinsKept(
                outer = { isClickable = true },
                inner = {
                    isClickable = true
                    isFocusable = true
                    isFocused = true
                    isSelected = true
                },
            )

        assertEquals(listOf("outer"), kept)
    }

    @Test
    fun readsWindowsTopMostFirstAndSkipsKeyboardAndOverlays() {
        val dialogText = node("android.widget.TextView", Rect(100, 800, 900, 900)) { text = "Allow?" }
        val dialogRoot = node("android.widget.FrameLayout", Rect(100, 700, 900, 1100)).with(dialogText)
        val dialog = window(dialogRoot, id = 2, layer = 5)
        val keyText = node("android.widget.TextView", Rect(0, 1500, 100, 1600), pkg = "com.ime") { text = "q" }
        val keyboard = window(keyText, id = 3, layer = 9, type = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        val app = window(settingsTree(), id = 1, layer = 1)

        val read = read(app, keyboard, dialog)

        assertEquals("Allow?", read.provisional(SnapshotDetail.BRIEF).first().name)
        assertEquals(
            2,
            read.elements
                .first()
                .element.window,
        )
        assertTrue(read.elements.none { it.element.name == "q" })
        assertTrue(read.keyboard)
        assertEquals(
            "every window a touch may land on, top-most first",
            listOf(3, 2, 1),
            read.touchWindows.map { it.id },
        )
        assertEquals(APP, read.pkg)
    }

    @Test
    fun theTopPackageIsTheHighestApplicationWindow() {
        val bar = node("android.widget.FrameLayout", Rect(0, 0, 1000, 100), pkg = "com.android.systemui")
        val systemUi = window(bar, id = 5, layer = 9, type = AccessibilityWindowInfo.TYPE_SYSTEM)
        val front = window(node("android.widget.FrameLayout", GEOMETRY.pixels, pkg = "com.front"), id = 2, layer = 3)
        val back = window(node("android.widget.FrameLayout", GEOMETRY.pixels, pkg = "com.back"), id = 1, layer = 1)

        assertEquals("com.front", ScreenReader.topPackage(listOf(back, systemUi, front)))
        assertNull(ScreenReader.topPackage(listOf(systemUi)))
    }

    @Test
    fun theTopApplicationIsTheHighestApplicationWindowEvenWhenItsPackageCannotBeRead() {
        val back = window(node("android.widget.FrameLayout", GEOMETRY.pixels, pkg = "com.back"), id = 1, layer = 1)
        val unreadable = window(null, id = 2, layer = 2)
        val front = window(node("android.widget.FrameLayout", GEOMETRY.pixels, pkg = "com.front"), id = 3, layer = 3)

        assertEquals(
            3 to "com.front",
            ScreenReader.topApplication(listOf(back, front))?.let { it.first.id to it.second },
        )
        assertNull("not the window under it", ScreenReader.topApplication(listOf(back, unreadable)))
        assertNull(ScreenReader.topPackage(listOf(back, unreadable)))
        assertEquals("the top readable one, as before", 1, ScreenReader.topApp(listOf(back, unreadable))?.first?.id)
    }

    @Test
    fun elementRefsAreValidAndUnique() {
        val refs = read().elements.map { it.element.ref }

        assertEquals(refs.toSet().size, refs.size)
        assertEquals(ElementRef("e1"), refs.first())
    }
}
