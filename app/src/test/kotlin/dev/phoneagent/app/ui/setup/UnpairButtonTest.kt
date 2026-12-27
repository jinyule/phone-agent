package dev.phoneagent.app.ui.setup

import android.content.Context
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.STEPS
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupIssue
import dev.phoneagent.app.setup.SetupState
import dev.phoneagent.app.setup.UnpairStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** "Unpair" at the page's foot: it asks first, and shows the unpairing under way. */
@RunWith(AndroidJUnit4::class)
class UnpairButtonTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = mutableListOf<SetupAction>()
    private val state = mutableStateOf(stateOf(SET_UP))
    private val restoration = StateRestorationTester(compose)
    private val unpair = SetupTags.page(SetupAction.UNPAIR)
    private val title = context.getString(R.string.setup_unpair_title)

    private fun stateOf(facts: SetupFacts) = SetupState(facts, STEPS.evaluate(facts), false)

    private fun show() {
        restoration.setContent { SetupScreen(state.value, false, { actions += it }, {}) { _, _ -> } }
        scrollTo(unpair)
    }

    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(tag))
    }

    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `it asks first, and only the dialog's own button unpairs, once`() {
        show()
        compose.onNodeWithTag(unpair).assert(hasText(context.getString(R.string.setup_action_unpair)))
        tap(unpair)
        compose.onNodeWithText(title).assertExists()
        assertEquals("nothing before the answer", emptyList<SetupAction>(), actions)
        tap(SetupTags.CONFIRM)
        assertEquals(listOf(SetupAction.UNPAIR), actions)
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test
    fun `cancelled it unpairs nothing, and asks again the next time`() {
        show()
        tap(unpair)
        tap(SetupTags.CONFIRM_CANCEL)
        compose.onNodeWithText(title).assertDoesNotExist()
        assertEquals(emptyList<SetupAction>(), actions)
        tap(unpair)
        compose.onNodeWithText(title).assertExists()
    }

    @Test
    fun `the question stays through a new activity`() {
        show()
        tap(unpair)
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(title).assertExists()
        assertEquals(emptyList<SetupAction>(), actions)
    }

    @Test
    fun `while the app unpairs the button says so and takes no taps, and then it is gone`() {
        show()
        compose.onNodeWithTag(unpair).assertIsEnabled()
        state.value = stateOf(SET_UP.copy(unpairing = UnpairStage.UNPAIRING))
        compose.waitForIdle()
        scrollTo(unpair)
        compose
            .onNodeWithTag(unpair)
            .assertIsNotEnabled()
            .assert(hasText(context.getString(R.string.setup_unpairing)))
        tap(unpair)
        compose.onNodeWithText(title).assertDoesNotExist()
        state.value = stateOf(SET_UP.copy(helperConnected = false, notPaired = NotPairedReason.USER_UNPAIRED))
        compose.waitForIdle()
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(unpair).assertDoesNotExist()
    }

    /** One that failed says [words] at the page's foot, how to go on, and no path; the button is there. */
    private fun assertSaysFailed(vararg words: String) {
        val facts = SET_UP.copy(helperConnected = false, notPaired = NotPairedReason.USER_UNPAIRED)
        state.value = stateOf(facts.copy(unpairing = UnpairStage.FAILED))
        show()
        val said = context.getString(R.string.setup_issue_unpair_failed)
        compose.onNodeWithTag(SetupTags.NOTICE).assert(hasText(said))
        compose.onNodeWithTag(unpair).assertIsEnabled()
        val expected = words.toList() + context.getString(R.string.setup_action_unpair)
        assertEquals(emptyList<String>(), expected.filterNot { it in said })
        assertFalse("no path: $said", '/' in said)
    }

    @Test
    fun `an unpairing that failed says that some is left, and to try again`() {
        assertSaysFailed("Not everything was unpaired", "to try again")
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese an unpairing that failed says that some is left, and to try again`() {
        assertSaysFailed("没有全部解除", "请再点一次")
    }

    /** What the user must know before, and is told after: [before] and [after] are the words for it. */
    private fun assertSaysWhatStays(
        before: List<String>,
        after: List<String>,
    ) {
        ReflectionHelpers.setStaticField(Build::class.java, "MODEL", "Test Phone")
        show()
        tap(unpair)
        val asked = context.getString(R.string.setup_unpair_text, "phoneagent@Test_Phone")
        compose.onNodeWithText(asked).assertExists()
        // As the system lists it, which takes no spaces.
        val missing = (before + "phoneagent@Test_Phone").filterNot { it in asked }
        assertEquals(emptyList<String>(), missing)
        for (issue in listOf(SetupIssue.USER_UNPAIRED, SetupIssue.USER_UNPAIRED_KEY_LEFT)) {
            val said = context.getString(issueText(issue))
            assertEquals("$issue", emptyList<String>(), after.filterNot { it in said })
            assertTrue(said, "phoneagent@" in said)
            assertFalse("no path: $said", '/' in said)
        }
    }

    @Test
    fun `it says what stops, and what the user removes in the system's own list`() {
        assertSaysWhatStays(
            before = listOf("stops the enhanced service", "any task on the background screen", "Paired devices"),
            after = listOf("You unpaired this app", "Paired devices", "Wireless debugging"),
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese it says what stops, and what the user removes in the system's own list`() {
        assertSaysWhatStays(
            before = listOf("增强服务会停掉", "后台屏上执行的任务也会停下", "“已配对的设备”"),
            after = listOf("你已经解除了配对", "“已配对的设备”", "“无线调试”"),
        )
    }
}
