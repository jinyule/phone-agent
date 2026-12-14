package dev.phoneagent.app.debug

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidAppCatalog
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.Question
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.QuestionAsked
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder
import java.io.FileNotFoundException

/** The shell reads the prompt the app's task waits on, and the apps; nobody else reads or answers anything. */
@RunWith(AndroidJUnit4::class)
class DebugTaskProviderTest {
    private val rig = DebugTaskRig()
    private val first = PromptId("prompt-1")
    private val card =
        ConfirmCard(ToolCallId("call-1"), ConfirmReason.SPEND, "pay", target = "Shop", amount = Money(PRICE, "CNY"))

    @After
    fun resetCaller() {
        ShadowBinder.reset()
    }

    @Test
    fun appsCanNeitherReadNorAnswer() {
        rig.start()
        rig.waitOn(ApprovalAsked(first, card, EXPIRES), first)
        ShadowBinder.setCallingUid(DebugTaskRig.APP_UID)
        for (path in listOf("prompt", "apps", "nowhere")) {
            assertThrows(path, SecurityException::class.java) { rig.provider.openFile(rig.uri(path), "r") }
        }
        assertThrows(SecurityException::class.java) {
            rig.answer("""{"task":"task-1","id":"prompt-1","reply":"approve"}""")
        }
        assertThrows(SecurityException::class.java) { rig.provider.call("nowhere", null, null) }
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), rig.task.run.answers)
    }

    @Test
    fun aTaskThatWaitsOnNoPromptReadsAsNull() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        assertEquals("""{"task":null,"prompt":null}""" + "\n", rig.read("prompt"))
        rig.start()
        assertEquals("""{"task":"task-1","prompt":null}""" + "\n", rig.read("prompt"))
    }

    @Test
    fun theCardReadsWithItsKindAsTheLogHasIt() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        rig.start()
        rig.waitOn(ApprovalAsked(first, card, EXPIRES), first)
        assertEquals(
            """{"task":"task-1","prompt":{"kind":"confirm","id":"prompt-1","card":{"callId":"call-1",""" +
                """"reason":"SPEND","action":"pay","target":"Shop","amount":{"minor":1250,"currency":"CNY"}}}}""" +
                "\n",
            rig.read("prompt"),
        )
    }

    @Test
    fun aQuestionAndAHandoffReadWithTheirKinds() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        rig.start()
        rig.waitOn(QuestionAsked(first, ToolCallId("call-1"), Question("Which size?", listOf("S", "M"))), first)
        val asked = rig.read("prompt")
        val second = PromptId("prompt-2")
        rig.waitOn(HandoffStarted(second, HandoffKind.LOGIN, "sign in to pay"), second)
        assertEquals(
            listOf(
                """{"task":"task-1","prompt":{"kind":"ask","id":"prompt-1",""" +
                    """"question":{"text":"Which size?","options":["S","M"]}}}""",
                """{"task":"task-1","prompt":{"kind":"handoff","id":"prompt-2",""" +
                    """"handoff":"LOGIN","reason":"sign in to pay"}}""",
            ),
            listOf(asked, rig.read("prompt")).map { it.removeSuffix("\n") },
        )
    }

    @Test
    fun theAppsReadAsTheTasksToolsSeeThem() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        install("com.example.shop", "Shop")
        val apps =
            Json
                .parseToJsonElement(rig.read("apps"))
                .jsonObject
                .getValue("apps")
                .jsonArray
        val expected = runBlocking { AndroidAppCatalog(rig.context).apps() }
        assertTrue(expected.toString(), AppEntry("com.example.shop", "Shop", launchable = true) in expected)
        assertEquals(expected.map { Json.encodeToJsonElement(AppEntry.serializer(), it) }, apps.toList())
    }

    @Test
    fun wrongModesPathsAndMethodsAreRefused() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        for ((path, mode) in listOf("prompt" to "w", "prompt" to "rw", "apps" to "w", "nowhere" to "r")) {
            val uri = rig.uri(path)
            assertThrows("$path $mode", FileNotFoundException::class.java) { rig.provider.openFile(uri, mode) }
        }
        assertThrows(IllegalArgumentException::class.java) { rig.provider.call("approve", null, null) }
    }

    private fun install(
        pkg: String,
        label: String,
    ) {
        val packages = shadowOf(rig.context.packageManager)
        packages.installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo =
                    ApplicationInfo().apply {
                        packageName = pkg
                        nonLocalizedLabel = label
                    }
            },
        )
        val main = ComponentName(pkg, "$pkg.Main")
        packages.addActivityIfNotPresent(main)
        val launcher = IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        packages.addIntentFilterForActivity(main, launcher)
    }

    private companion object {
        const val PRICE = 1250L
        const val EXPIRES = 100L
    }
}
