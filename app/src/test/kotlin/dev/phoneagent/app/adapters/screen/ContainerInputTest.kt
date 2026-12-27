package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A ref to a clickable layout must never write to the password field it contains. */
@RunWith(AndroidJUnit4::class)
class ContainerInputTest {
    private val field =
        node("android.widget.EditText", Rect(80, 420, 920, 500)) {
            isEditable = true
            isPassword = true
            isFocused = true
            hintText = "银行卡号"
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
        }
    private val group =
        node("android.widget.LinearLayout", Rect(40, 400, 960, 520)) {
            isClickable = true
            contentDescription = "请填写"
        }.with(field)
    private val host = FakeHost().apply { show(group) }

    @Test
    fun thePolicyHandsOffTypingByTheContainerRef() =
        runTest {
            val shot = mainPort(host).snapshot()
            val container = shot.elements.single { it.name == "请填写" }
            assertEquals(container.ref, shot.elements.single { it.secret }.parent)
            val args =
                buildJsonObject {
                    put("screen", shot.id.value)
                    put("ref", container.ref.value)
                    put("text", "hi")
                }
            val task = TaskId("t1")
            val call = ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_type", args, "填写")
            val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
            val intent = rules.resolver.resolve(call, RiskClass.WRITE, shot)
            val context = PolicyContext(task, SecurityLevel.STANDARD, false, shot)
            assertTrue(rules.engine.evaluate(call, intent, context) is Verdict.HandOff)
        }

    @Test
    fun evenAnUncheckedActionCannotWriteThroughTheContainer() =
        runTest {
            val port = mainPort(host)
            val shot = port.snapshot()
            val container = shot.elements.single { it.name == "请填写" }
            val outcome = port.act(UiAction.Type(Target.Ref(container.ref), "hi"), shot.id, shot.id)
            assertFalse(AccessibilityNodeInfo.ACTION_SET_TEXT in field.log.ids)
            assertEquals(0, host.imeRequests)
            assertFalse(AccessibilityNodeInfo.ACTION_PASTE in field.log.ids)
            assertTrue(outcome.status is ActionOutcome.Status.Failed)
        }
}
