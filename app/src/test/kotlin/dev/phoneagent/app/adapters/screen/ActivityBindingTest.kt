package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.OcrLine
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

private const val SETTINGS = "com.android.settings"
private const val MAIN = "$APP.MainActivity"
private const val SECOND = "$APP.SecondActivity"
private const val DIALOG = "android.app.AlertDialog"
private const val POPUP = "android.widget.PopupWindow\$PopupDecorView"
private const val AGENT_DISPLAY = 5

/**
 * The activity a snapshot names is the one the top window's own window-state change named; a top
 * window that said none (a dialog, a popup, a window whose change was not seen) has none, and does
 * not take one from another window of its app. The activity of the app's latest change, whichever
 * window it came from, is kept beside it for the policy alone ([ScreenSnapshot.packageActivity]),
 * so the production rules still refuse a dialog over a sensitive settings page. Each cell asserts
 * both values.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ActivityBindingTest {
    private val host = FakeHost()
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    /** The classes [system] was asked about, in order. */
    private val lookups = ArrayList<String>()

    /** The activities of the apps here; dialogs and popups are not. */
    private val system: ScreenSystem =
        object : ScreenSystem by TestSystem() {
            override fun isActivity(
                packageName: String,
                className: String,
            ): Boolean {
                lookups += className
                return className.startsWith("$packageName.")
            }
        }

    /** Fingerprints the activity it is given along with the content, so a test sees which one it was. */
    private val analyzer =
        object : SnapshotAnalyzer by RefDiffAnalyzer() {
            override fun fingerprint(
                pkg: String?,
                activity: String?,
                elements: List<UiElement>,
                ocr: List<OcrLine>?,
            ): String = "$activity#" + RefDiffAnalyzer().fingerprint(pkg, activity, elements, ocr)
        }

    private fun TestScope.port(displayId: Int = 0): AndroidScreen =
        AndroidScreen(
            surface = SurfaceRef(displayId, if (displayId == 0) SurfaceKind.MAIN else SurfaceKind.AGENT),
            connection = { host },
            system = system,
            analyzer = analyzer,
            options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
        )

    private fun text(
        said: String,
        bounds: Rect,
        pkg: String = APP,
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds, pkg) { text = said }

    /** Window [id] of [pkg] on [displayId], showing [nodes] under a root of [bounds]; a higher id is above. */
    private fun shown(
        id: Int,
        vararg nodes: AccessibilityNodeInfo,
        pkg: String = APP,
        displayId: Int = 0,
        bounds: Rect = GEOMETRY.pixels,
    ): AccessibilityWindowInfo {
        val root = node("android.widget.FrameLayout", bounds, pkg).with(*nodes)
        val window = window(root, id = id, layer = id, displayId = displayId)
        shadowOf(window).setBoundsInScreen(bounds)
        return window
    }

    private fun state(
        className: String,
        windowId: Int,
        pkg: String = APP,
        displayId: Int = 0,
    ) = A11yEvent(displayId, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, pkg, className, windowId)

    /** The activity a snapshot names, then the one it keeps for the policy. */
    private fun ScreenSnapshot.activities(): Pair<String?, String?> = activity to packageActivity

    /** An activity's page in window 1 and, above it, a dialog of the same app in window 2. */
    private fun dialogOverPage() {
        val page = shown(1, text("Home", Rect(0, 100, 1000, 200)))
        val dialog = shown(2, button("OK", Rect(300, 1000, 700, 1100)), bounds = Rect(100, 800, 900, 1200))
        host.windows = mapOf(0 to listOf(page, dialog))
    }

    @Test
    fun aTopWindowWhoseOwnChangeNamesNoActivityHasNoneNotTheOneOfTheWindowUnderIt() =
        runTest {
            dialogOverPage()
            host.windowStates = listOf(state(DIALOG, 2), state(MAIN, 1))

            val snapshot = port().snapshot()

            // The fingerprint digests the activity the snapshot names.
            assertEquals(
                (null to MAIN) to analyzer.fingerprint(APP, null, snapshot.elements, null),
                snapshot.activities() to snapshot.fingerprint,
            )
        }

    @Test
    fun aTopWindowWithoutAnyChangeOfItsOwnHasNoActivityThoughTheAppsLatestChangeIsNoActivity() =
        runTest {
            dialogOverPage()
            // The app's latest change is a popup of a third window; the one before it, the page's activity.
            host.windowStates = listOf(state(POPUP, 3), state(MAIN, 1))

            assertEquals(null to MAIN, port().snapshot().activities())
        }

    @Test
    fun aTopWindowWhoseOwnChangeNamesAnActivityHasIt() =
        runTest {
            dialogOverPage()
            host.windowStates = listOf(state(SECOND, 2), state(MAIN, 1))

            assertEquals(SECOND to null, port().snapshot().activities())
        }

    @Test
    fun onceThePackagesActivityIsFoundOnlyTheTopWindowsChangesAreLookedUp() =
        runTest {
            // The page's change is the app's latest; a popup of window 3 changed before the dialog's.
            dialogOverPage()
            host.windowStates = listOf(state(MAIN, 1), state(POPUP, 3), state(SECOND, 2))

            assertEquals(SECOND to MAIN, port().snapshot().activities())
            assertEquals(listOf(MAIN, SECOND), lookups)
        }

    @Test
    fun aTopWindowWithoutAChangeOfItsOwnHasNoMoreLookupsOnceThePackagesActivityIsFound() =
        runTest {
            // Neither the popup's change nor the page's older one can be the dialog's.
            dialogOverPage()
            host.windowStates =
                listOf(state(MAIN, 1), state(POPUP, 3), state(SECOND, 1), state(DIALOG, A11yEvent.NO_WINDOW))

            assertEquals(null to MAIN, port().snapshot().activities())
            assertEquals(listOf(MAIN), lookups)
        }

    @Test
    fun theTopWindowsOwnActivityIsTakenOverANewerChangeOfAnotherWindowOfTheApp() =
        runTest {
            // Two activities of the app side by side (multi-window); the lower one changed last.
            val left = shown(1, text("Left", Rect(0, 100, 500, 200)), bounds = Rect(0, 0, 500, 2000))
            val right = shown(2, text("Right", Rect(500, 100, 1000, 200)), bounds = Rect(500, 0, 1000, 2000))
            host.windows = mapOf(0 to listOf(left, right))
            host.windowStates = listOf(state(MAIN, 1), state(SECOND, 2))

            assertEquals(SECOND to MAIN, port().snapshot().activities())
        }

    @Test
    fun aChangeThatNamesNoWindowNamesTheActivityOfNone() =
        runTest {
            dialogOverPage()
            host.windowStates = listOf(state(SECOND, A11yEvent.NO_WINDOW))

            assertEquals(null to SECOND, port().snapshot().activities())
        }

    @Test
    fun eachDisplayNamesTheActivityOfItsOwnTopWindow() =
        runTest {
            // The app on the user's display and on the agent's; each display keeps its own changes. On
            // the agent's, another window of the app (6, not shown any more) changed after the top one.
            host.sizes = host.sizes + (AGENT_DISPLAY to host.sizes.getValue(0))
            host.windows =
                mapOf(
                    0 to listOf(shown(1, text("Main", Rect(0, 100, 1000, 200)))),
                    AGENT_DISPLAY to
                        listOf(shown(7, text("Agent", Rect(0, 100, 1000, 200)), displayId = AGENT_DISPLAY)),
                )
            host.windowStatesOn =
                mapOf(
                    0 to listOf(state(MAIN, 1)),
                    AGENT_DISPLAY to
                        listOf(state(MAIN, 6, displayId = AGENT_DISPLAY), state(SECOND, 7, displayId = AGENT_DISPLAY)),
                )

            val main = port().snapshot().activities()
            val agent = port(AGENT_DISPLAY).snapshot().activities()
            // A dialog on the agent's display, its page's change seen only on the user's display.
            host.windowStatesOn =
                mapOf(0 to listOf(state(MAIN, 7)), AGENT_DISPLAY to listOf(state(DIALOG, 7, displayId = AGENT_DISPLAY)))
            val dialog = port(AGENT_DISPLAY).snapshot().activities()

            assertEquals(listOf(MAIN to null, SECOND to MAIN, null to null), listOf(main, agent, dialog))
        }

    private fun tap(
        on: ScreenSnapshot,
        name: String,
    ): ToolCall {
        val ref = on.elements.single { it.name == name }.ref
        val args = mapOf("screen" to JsonPrimitive(on.id.value), "ref" to JsonPrimitive(ref.value))
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_tap", JsonObject(args), "继续")
    }

    /** The production policy's verdict on tapping [name] on [screen]. */
    private fun verdictOf(
        screen: ScreenSnapshot,
        name: String,
    ): Verdict {
        val call = tap(screen, name)
        val context =
            PolicyContext(
                task,
                SecurityLevel.STANDARD,
                unattended = false,
                screen = screen,
                operatedPackages = setOf(SETTINGS),
            )
        return rules.engine.evaluate(call, rules.resolver.resolve(call, RiskClass.WRITE, screen), context)
    }

    /**
     * A modal dialog of the settings app in window 2, saying [said] with [buttons], over the page
     * of [page] in window 1, which the system no longer reports to accessibility.
     */
    private fun settingsDialog(
        page: String,
        said: String,
        vararg buttons: String,
    ) {
        val nodes =
            listOf(text(said, Rect(150, 850, 850, 950), SETTINGS)) +
                buttons.mapIndexed { i, name ->
                    button(name, Rect(200 + i * 300, 1050, 450 + i * 300, 1150), SETTINGS)
                }
        val dialog = shown(2, *nodes.toTypedArray(), pkg = SETTINGS, bounds = Rect(100, 800, 900, 1200))
        host.windows = mapOf(0 to listOf(dialog))
        host.windowStates = listOf(state(DIALOG, 2, SETTINGS), state("$SETTINGS.$page", 1, SETTINGS))
    }

    @Test
    fun aDialogOverTheAccessibilityPageIsRefusedAsASensitivePage() =
        runTest {
            val accessibility = "Settings\$AccessibilitySettingsActivity"
            settingsDialog(accessibility, "要允许“Demo”完全控制您的设备吗？", "允许", "拒绝")
            val screen = port().snapshot()

            assertEquals(
                (null to "$SETTINGS.$accessibility") to "hard.sensitive_settings",
                screen.activities() to (verdictOf(screen, "允许") as? Verdict.Refuse)?.reason,
            )
        }

    @Test
    fun aDialogOverAnOrdinarySettingsPageIsNotRefusedAsASensitivePage() =
        runTest {
            settingsDialog("Settings\$WifiSettingsActivity", "DemoNet", "连接", "取消")
            val screen = port().snapshot()

            assertEquals(
                (null to "$SETTINGS.Settings\$WifiSettingsActivity") to null,
                screen.activities() to (verdictOf(screen, "连接") as? Verdict.Refuse)?.reason,
            )
        }

    @Test
    fun aDialogOverTheAppInfoPageOfThisAppIsRefusedForThisApp() =
        runTest {
            val details = "applications.InstalledAppDetailsTop"
            settingsDialog(details, "PhoneAgent", "确定", "取消")
            val screen = port().snapshot()

            assertEquals(
                (null to "$SETTINGS.$details") to "hard.own_app",
                screen.activities() to (verdictOf(screen, "确定") as? Verdict.Refuse)?.reason,
            )
        }

    @Test
    fun aPageWhoseOwnActivityIsOrdinaryIsRefusedWhenThePackagesLatestOneIsSensitive() =
        runTest {
            // Two windows of the settings app, each with an activity of its own: the top one an
            // ordinary page, the one under it the accessibility page, whose change came last.
            val wifi = "$SETTINGS.Settings\$WifiSettingsActivity"
            val accessibility = "$SETTINGS.Settings\$AccessibilitySettingsActivity"
            settingsDialog("Settings\$WifiSettingsActivity", "DemoNet", "连接", "取消")
            host.windowStates = listOf(state(accessibility, 1, SETTINGS), state(wifi, 2, SETTINGS))
            val screen = port().snapshot()

            assertEquals(
                (wifi to accessibility) to "hard.sensitive_settings",
                screen.activities() to (verdictOf(screen, "连接") as? Verdict.Refuse)?.reason,
            )
        }

    @Test
    fun theActivityOfThePageUnderADialogIsFoundBehindSevenNewerChanges() =
        runTest {
            val accessibility = "Settings\$AccessibilitySettingsActivity"
            settingsDialog(accessibility, "要允许“Demo”完全控制您的设备吗？", "允许", "拒绝")
            // A display keeps its last eight changes; the page's own is the oldest of them. The
            // newer ones name no activity of the settings app: the dialog's, its panes', and
            // activities of another app.
            host.windowStates =
                listOf(
                    state(DIALOG, 2, SETTINGS),
                    state("android.widget.FrameLayout", 2, SETTINGS),
                    state(MAIN, 3),
                    state("android.widget.LinearLayout", 1, SETTINGS),
                    state(DIALOG, 2, SETTINGS),
                    state(SECOND, 4),
                    state("android.view.View", 1, SETTINGS),
                    state("$SETTINGS.$accessibility", 1, SETTINGS),
                )
            val screen = port().snapshot()

            assertEquals(
                (null to "$SETTINGS.$accessibility") to "hard.sensitive_settings",
                screen.activities() to (verdictOf(screen, "允许") as? Verdict.Refuse)?.reason,
            )
        }

    @Test
    fun aNewerChangeOfAnotherPackageIsNotTakenThoughItsClassIsAnActivityOfThisOne() =
        runTest {
            dialogOverPage()
            // Another package's change, newest, names a class this app's activity lookup takes as
            // one of its own (both share a namespace); its window is gone from the display.
            val shared = state("$APP.SharedActivity", 3, "com.example.other")
            host.windowStates = listOf(shared, state(MAIN, 1), state(SECOND, 2))

            assertEquals(SECOND to MAIN, port().snapshot().activities())
        }

    /**
     * The effect of tapping OK on a dialog of the app (window 2) over its page (window 1), and the
     * activities of the read after it, with the display's changes [before] the tap and [after] it;
     * the windows and what they show stay as they were.
     */
    private suspend fun TestScope.tapOk(
        before: List<A11yEvent>,
        after: List<A11yEvent>,
    ): Pair<ActionOutcome.Effect, Pair<String?, String?>?> {
        val ok = button("OK", Rect(300, 1000, 700, 1100))
        val page = shown(1, text("Home", Rect(0, 100, 1000, 200)))
        host.windows = mapOf(0 to listOf(page, shown(2, ok, bounds = Rect(100, 800, 900, 1200))))
        host.windowStates = before
        ok.log.answer = { _, _ -> true.also { host.windowStates = after } }
        val screen = port()
        val shot = screen.snapshot()
        val tap = UiAction.Tap(Target.Ref(shot.elements.single { it.name == "OK" }.ref))
        val outcome = screen.act(tap, shot.id, shot.id)
        return outcome.effect to outcome.after?.activities()
    }

    @Test
    fun theTopWindowsOwnChangePushedOutOfTheEightKeptChangesTheScreen() =
        runTest {
            // The dialog's own change is the oldest of the eight kept; one more change of another
            // package pushes it out. The package's latest activity stays the page's.
            val other = state(POPUP, 3, "com.example.other")
            val kept = listOf(state(MAIN, 1)) + List(6) { other } + state(SECOND, 2)

            assertEquals(ActionOutcome.Effect.CHANGED to (null to MAIN), tapOk(kept, listOf(other) + kept.take(7)))
        }

    @Test
    fun aChangeOfTheWindowUnderTheTopOneLeavesTheScreenAsItWas() =
        runTest {
            // The page under the dialog says its activity only after the tap: the dialog's own stays.
            val dialog = state(SECOND, 2)

            val effect = tapOk(listOf(dialog), listOf(state(MAIN, 1), dialog))

            assertEquals(ActionOutcome.Effect.NO_CHANGE to (SECOND to MAIN), effect)
        }

    @Test
    fun aTopWindowWithoutAnIdTakesNoActivityFromAChangeWithoutOne() =
        runTest {
            host.windows = mapOf(0 to listOf(shown(A11yEvent.NO_WINDOW, text("Home", Rect(0, 100, 1000, 200)))))
            host.windowStates = listOf(state(MAIN, A11yEvent.NO_WINDOW))

            assertEquals(null to MAIN, port().snapshot().activities())
        }
}
