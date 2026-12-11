package dev.phoneagent.app

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.view.WindowManager
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.adapters.surface.ready
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerService
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerState
import dev.phoneagent.app.server.ToolServerStore
import dev.phoneagent.app.server.awaitUntil
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.ui.chat.ChatTags
import dev.phoneagent.app.ui.setup.SetupTags
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.File

private const val WAIT_MS = 5_000L

/** The status bar, navigation bar and keyboard heights in the tests, in pixels. */
private const val STATUS_PX = 24f
private const val NAVIGATION_PX = 48f
private const val IME_PX = 200

@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class MainActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun openingWithTheComputerSettingOnStartsTheServersService() {
        ToolServerStore(context.filesDir, context.noBackupFilesDir).save(ToolServerSettings(enabled = true))
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitUntil("the server's service started") {
                shadowOf(context as Application).peekNextStartedService()?.component?.className ==
                    ToolServerService::class.java.name
            }
        }
    }

    @Test
    fun openingWithTheComputerSettingOffStartsNoService() {
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitUntil("the setting read") {
                ToolServerHub
                    .of(context)
                    .store.state.value is ToolServerState.Loaded
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(null, shadowOf(context as Application).peekNextStartedService())
        }
    }

    /**
     * The app showing the computer page, its setting read [on] or off; then, as the shell opens the
     * page, an intent for it while it shows. Returns the service the intent started, if any.
     */
    private fun serviceStartedByAnIntentWhileShowing(on: Boolean): Intent? {
        val activity = Robolectric.buildActivity(MainActivity::class.java, computerPage()).setup()
        try {
            val hub = ToolServerHub.of(context)
            val app = shadowOf(context as Application)
            awaitUntil("the setting read") { hub.store.state.value is ToolServerState.Loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("off: nothing started", null, app.peekNextStartedService())
            // As the shell turns it on, then opens the computer page, which is in front already.
            if (on) hub.store.update { it.copy(enabled = true) }
            activity.newIntent(computerPage())
            shadowOf(Looper.getMainLooper()).idle()
            return app.peekNextStartedService()
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun theComputerSettingTurnedOnFromOutsideStartsTheServiceOnceThePageIsOpenedWhileItShows() {
        val started = serviceStartedByAnIntentWhileShowing(on = true)
        assertEquals(ToolServerService::class.java.name, started?.component?.className)
    }

    @Test
    fun withTheComputerSettingOffThePageOpenedWhileItShowsStartsNoService() {
        assertEquals(null, serviceStartedByAnIntentWhileShowing(on = false))
    }

    private fun computerPage() = Intent(context, MainActivity::class.java).putExtra(EXTRA_PAGE, PAGE_COMPUTER)

    @Test
    fun theComputerPageIsATabAndBackReturnsToTheChat() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.nav_computer)).performClick()
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertExists()
            scenario.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
        }
    }

    @Test
    fun anIntentNamingTheComputerPageOpensIt() {
        ActivityScenario.launch<MainActivity>(computerPage()).use {
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertExists()
        }
    }

    @Test
    fun anIntentNamingNoPageOrAnotherOpensTheChat() {
        val other = Intent(context, MainActivity::class.java).putExtra(EXTRA_PAGE, "models")
        ActivityScenario.launch<MainActivity>(other).use {
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
        }
    }

    @Test
    fun anIntentNamingTheComputerPageOpensItWhileTheAppIsOpen() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            activity.newIntent(computerPage())
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertExists()
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun aRecreatedActivityStaysOnThePageTheUserChose() {
        ActivityScenario.launch<MainActivity>(computerPage()).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertExists()
            compose.onNodeWithText(context.getString(R.string.nav_chat)).performClick()
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            scenario.recreate()
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertDoesNotExist()
        }
    }

    private fun setupPage() = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_SETUP, true)

    @Test
    fun anIntentAskingForTheSetupOpensIt() {
        ActivityScenario.launch<MainActivity>(setupPage()).use {
            awaitText(context.getString(R.string.setup_intro))
        }
    }

    @Test
    fun anIntentAskingForTheSetupOpensItWhileTheAppIsOpen() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            activity.newIntent(setupPage())
            awaitText(context.getString(R.string.setup_intro))
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun theSetupAskedForAfterTheComputerPageOpensTheSetup() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, computerPage()).setup()
        try {
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertExists()
            activity.newIntent(setupPage())
            awaitText(context.getString(R.string.setup_intro))
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertDoesNotExist()
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun theComputerPageAskedForAfterTheSetupOpensItAndTheSetupOpensAgainWhenAskedAgain() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, setupPage()).setup()
        try {
            awaitText(context.getString(R.string.setup_intro))
            activity.newIntent(computerPage())
            compose.onNodeWithText(context.getString(R.string.computer_risk)).assertExists()
            compose.onNodeWithText(context.getString(R.string.setup_intro)).assertDoesNotExist()
            activity.newIntent(setupPage())
            awaitText(context.getString(R.string.setup_intro))
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun opensOnAnEmptyChatWithTheModelSettingsOneTabAway() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            compose.onNodeWithText(context.getString(R.string.nav_models)).performClick()
            awaitText(context.getString(R.string.settings_none))
        }
    }

    @Test
    fun backFromTheModelSettingsReturnsToTheChat() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            compose.onNodeWithText(context.getString(R.string.nav_models)).performClick()
            awaitText(context.getString(R.string.settings_none))
            scenario.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            scenario.onActivity { activity -> assertFalse(activity.isFinishing) }
        }
    }

    @Test
    fun theBannerOnTheChatOpensThePhoneSetupAndBackReturnsToTheChat() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            compose.waitUntil(WAIT_MS) { exists(hasTestTag(SetupTags.BANNER)) }
            compose.onNodeWithTag(SetupTags.BANNER).performClick()
            awaitText(context.getString(R.string.setup_intro))
            scenario.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            scenario.onActivity { activity -> assertFalse(activity.isFinishing) }
        }
    }

    @Test
    fun thePhoneSetupIsATabAndReadsThePermissionAgainWhenTheAppComesBack() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.nav_setup)).performClick()
            val todo = context.getString(R.string.setup_status_todo)
            // Wi-Fi is the last fact that changes by itself: once it is settled, only a refresh reads again.
            compose.waitUntil(WAIT_MS) { exists(hasText(todo) and inCard(SetupStep.WIFI)) }
            compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(SetupTags.step(SetupStep.PERMISSION)))
            val done = hasText(context.getString(R.string.setup_status_done)) and inCard(SetupStep.PERMISSION)
            compose.onNode(hasText(todo) and inCard(SetupStep.PERMISSION)).assertExists()
            shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
            compose.waitForIdle()
            compose.onNode(done).assertDoesNotExist()
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(WAIT_MS) { exists(done) }
        }
    }

    private fun inCard(step: SetupStep) = hasAnyAncestor(hasTestTag(SetupTags.step(step)))

    private fun exists(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    /**
     * Waits for [text] on a page that shows it only once the page's first read is done: the setup
     * and the model settings read on the IO dispatcher, which waiting for idle does not wait for.
     * Reading the nodes on each try also runs the main looper, where the read's result lands; once
     * the text is there, exactly one node shows it.
     */
    private fun awaitText(text: String) {
        compose.waitUntil(WAIT_MS) { exists(hasText(text)) }
        compose.onNodeWithText(text).assertExists()
    }

    @Test
    fun backFromTheChatLeavesTheApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertExists()
            scenario.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
            scenario.onActivity { activity -> assertTrue(activity.isFinishing) }
        }
    }

    @Test
    fun theKeyboardLiftsTheComposerOntoItAndLeavesTheTabsUnderTheStatusBar() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // Reads back the manifest's adjustResize; the deprecation is for setting it in code.
            @Suppress("DEPRECATION")
            val resize = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            scenario.onActivity { activity ->
                assertEquals(
                    "the system leaves the window alone and hands the keyboard to the page",
                    resize,
                    activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
                )
            }
            val root =
                compose
                    .onRoot()
                    .fetchSemanticsNode()
                    .boundsInRoot.bottom
            val input = compose.onNodeWithTag(ChatTags.INPUT)

            fun bottom() = input.fetchSemanticsNode().boundsInRoot.bottom

            fun tabs() =
                compose
                    .onNodeWithText(context.getString(R.string.nav_chat))
                    .fetchSemanticsNode()
                    .boundsInRoot.top

            scenario.onActivity { activity -> activity.applyInsets(keyboard = 0) }
            compose.waitForIdle()
            assertTrue("the tabs are under the status bar", tabs() >= STATUS_PX)
            val tabsTop = tabs()
            // The composer's own margin above the navigation bar.
            val margin = root - NAVIGATION_PX - bottom()
            assertTrue(margin >= 0f)

            scenario.onActivity { activity -> activity.applyInsets(keyboard = IME_PX) }
            compose.waitForIdle()
            // The keyboard covers the navigation bar: its inset already holds it, so it counts once.
            assertEquals("right on the keyboard", root - IME_PX - margin, bottom(), 1f)
            assertEquals("the tabs stay put", tabsTop, tabs(), 0f)
            compose.onNodeWithText(context.getString(R.string.chat_empty)).assertIsDisplayed()
        }
    }

    /** What the system sends the window: the status and navigation bars, and a [keyboard] px keyboard (0: none). */
    private fun Activity.applyInsets(keyboard: Int) {
        val insets =
            WindowInsetsCompat
                .Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_PX.toInt(), 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAVIGATION_PX.toInt()))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard))
                .setVisible(WindowInsetsCompat.Type.ime(), keyboard > 0)
                .build()
        ViewCompat.dispatchApplyWindowInsets(window.decorView, insets)
    }

    @Test
    fun theFirstCommandWaitsForTheAnswerToTheNotificationPermission() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithTag(ChatTags.INPUT).performTextInput("open settings")
            compose.onNodeWithTag(ChatTags.SEND).performClick()
            compose.waitForIdle()
            assertEquals("not sent while the dialog shows", TaskView(), Tasks.of(context).view.value)
            scenario.onActivity { activity ->
                val request = shadowOf(activity).lastRequestedPermission
                assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
                @Suppress("DEPRECATION") // How the system answers a permission request; the registry reads it here.
                activity.onRequestPermissionsResult(
                    request.requestCode,
                    request.requestedPermissions,
                    intArrayOf(PackageManager.PERMISSION_DENIED),
                )
            }
            // Denied, the command still goes: without a model it cannot start. The start waits for the
            // model settings' first read, so the problem shows only once that read is done.
            awaitText(context.getString(R.string.task_problem_no_model))
            assertEquals(
                TaskProblem.NO_MODEL,
                Tasks
                    .of(context)
                    .view.value.problem,
            )
        }
    }

    @Test
    fun savedSettingsWithoutTheirKeyAskForItInsteadOfFailingThePage() {
        // What a restore of filesDir without noBackupFilesDir looks like: settings, but no key file.
        File(context.filesDir, ModelSettingsFile.NAME)
            .writeText(Json.encodeToString(serializer<ModelSettings>(), SettingsFixtures.settings()))
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(context.getString(R.string.nav_models)).performClick()
            awaitText(context.getString(R.string.settings_key_again, "DeepSeek"))
            compose.onNodeWithText(context.getString(R.string.settings_broken_title)).assertDoesNotExist()
        }
    }

    @Test
    fun theChatNamesTheAppsALostDisplayMayHaveLeftMuted() =
        runTest {
            val source = FakeSource()
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            surfaces.ready(TaskId("t1"))
            surfaces.started(TaskId("t1"), "com.mail")
            source.connect(null)
            runCurrent()
            AppSurfaces.install(context, surfaces)

            ActivityScenario.launch(MainActivity::class.java).use {
                val hint = hasText(context.getString(R.string.muted_apps, "com.mail"))
                compose.waitUntil(WAIT_MS) { exists(hint) }
            }
        }

    @Test
    fun aBrokenSettingsFileShowsTheResetPage() {
        File(context.filesDir, ModelSettingsFile.NAME).writeText("{ not json")
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(context.getString(R.string.nav_models)).performClick()
            awaitText(context.getString(R.string.settings_broken_title))
            compose.onNodeWithText(context.getString(R.string.settings_reset)).assertExists()
        }
    }
}
