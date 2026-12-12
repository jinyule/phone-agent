package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

private const val OTHER = "com.example.other"
private const val HISTORIES = 1500
private const val MAX_EVENTS = 10

/**
 * On random window-state histories, a snapshot's activities are checked against the lookup the
 * port made before a snapshot named only its top window's own activity (the package's latest
 * change that names one of its activities, from any window): that one is always one of the two
 * values the policy reads, it is the [packageActivity][dev.phoneagent.core.ports.ScreenSnapshot.packageActivity]
 * whenever it is not the top window's own, and the scan looks up whether a class is an activity
 * at least as often as that lookup did, so it never stops short of the change it found.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ActivitySupersetTest {
    private val activities = setOf("$APP.A1", "$APP.A2", "$OTHER.B")
    private var lookups = 0

    private fun isOne(
        packageName: String,
        className: String,
    ) = className in activities && className.startsWith("$packageName.")

    private val system: ScreenSystem =
        object : ScreenSystem by TestSystem() {
            override fun isActivity(
                packageName: String,
                className: String,
            ): Boolean {
                lookups++
                return isOne(packageName, className)
            }
        }

    /** The classes the events of [pkg] name, newest first, until the first that is an activity. */
    private fun earlierLookups(
        pkg: String?,
        events: List<A11yEvent>,
    ): List<String> {
        if (pkg == null) return emptyList()
        val named = events.filter { it.packageName == pkg }.mapNotNull { it.className }
        val found = named.indexOfFirst { isOne(pkg, it) }
        return if (found < 0) named else named.take(found + 1)
    }

    /** The activity the port named before: the last of [earlierLookups] when it is one. */
    private fun earlier(
        pkg: String?,
        events: List<A11yEvent>,
    ): String? = pkg?.let { earlierLookups(it, events).lastOrNull()?.takeIf { name -> isOne(it, name) } }

    /** The top window's own: its latest change, by its window id, that names an activity of [pkg]. */
    private fun own(
        pkg: String?,
        top: Int?,
        events: List<A11yEvent>,
    ): String? =
        events
            .firstOrNull { event ->
                pkg != null && event.packageName == pkg && event.className != null &&
                    isOne(pkg, event.className) && event.windowId != A11yEvent.NO_WINDOW &&
                    event.windowId == top
            }?.className

    /** One random history: the display's windows (top window [top] of [pkg]) and its changes. */
    private class History(
        val pkg: String?,
        val top: Int?,
        val windows: Map<Int, List<AccessibilityWindowInfo>>,
        val events: List<A11yEvent>,
    )

    private fun history(seed: Int): History {
        val random = Random(seed)
        val top = random.nextInt(1, 4)
        // 0: no window; 1: a root that cannot be read; 2: another package's window; else this one's.
        val kind = random.nextInt(10)
        val pkg =
            when (kind) {
                0, 1 -> null
                2 -> OTHER
                else -> APP
            }
        val windows =
            when (kind) {
                0 -> {
                    emptyMap()
                }

                1 -> {
                    mapOf(0 to listOf(window(null, id = top, layer = top)))
                }

                else -> {
                    val shown = pkg ?: APP
                    val text = node("android.widget.TextView", Rect(0, 100, 1000, 200), shown) { text = "t$seed" }
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, shown).with(text)
                    mapOf(0 to listOf(window(root, id = top, layer = top)))
                }
            }
        val packages = listOf(APP, APP, APP, OTHER, null)
        val classes = listOf(null, "$APP.A1", "$APP.A2", "$APP.Dialog", "$OTHER.B", "android.app.AlertDialog")
        val ids = listOf(A11yEvent.NO_WINDOW, 1, 2, 3)
        val events =
            List(random.nextInt(0, MAX_EVENTS + 1)) {
                val type = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                A11yEvent(0, type, packages.random(random), classes.random(random), ids.random(random))
            }
        return History(pkg, top.takeIf { pkg != null }, windows, events)
    }

    private fun TestScope.port(host: FakeHost): AndroidScreen =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { host },
            system = system,
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
        )

    @Test
    fun theActivityTheTopWindowDoesNotNameIsKeptForThePolicyOnEveryHistory() =
        runTest {
            val host = FakeHost()
            val wrong = ArrayList<String>()
            val shapes = sortedMapOf<String, Int>()
            repeat(HISTORIES) { seed ->
                val history = history(seed)
                host.windows = history.windows
                host.windowStates = history.events
                val before = earlier(history.pkg, history.events)
                val own = own(history.pkg, history.top, history.events)
                lookups = 0
                val snapshot = port(host).snapshot()
                val deep = lookups >= earlierLookups(history.pkg, history.events).size
                val got = Triple(snapshot.activity, snapshot.packageActivity, deep)
                val want = Triple(own, before.takeIf { it != own }, true)
                if (snapshot.pkg != history.pkg || got != want) {
                    wrong += "seed $seed: ${history.events}, top ${history.top}: $got, want $want ($lookups lookups)"
                }
                val shape =
                    when {
                        before == null -> "none before"
                        own == before -> "own is the one before"
                        own == null -> "kept: none of its own"
                        else -> "kept: another of its own"
                    }
                shapes[shape] = (shapes[shape] ?: 0) + 1
            }

            // Every shape comes up, so no part of the comparison holds for want of a case.
            assertEquals(emptyList<String>() to 4, wrong.take(5) to shapes.size)
        }
}
