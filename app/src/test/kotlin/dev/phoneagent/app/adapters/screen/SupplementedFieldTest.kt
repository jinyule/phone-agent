package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A text field named only by its supplemental description, as Chrome names the fields of a web
 * page from API 36: that is its name, after its description and the node labelling it, shown, cut
 * and compared like any other name. Nothing else takes a name from it, and below API 36 there is none.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.BAKLAVA], shadows = [NameQueryShadow::class])
class SupplementedFieldTest {
    private val host = FakeHost()

    private fun field(setup: AccessibilityNodeInfo.() -> Unit): AccessibilityNodeInfo =
        node("android.widget.EditText", Rect(100, 500, 900, 600)) {
            text = ""
            isEditable = true
            setup()
        }

    /** [setup]'s field as a read shows it. */
    private fun shown(setup: AccessibilityNodeInfo.() -> Unit): UiElement {
        host.show(field(setup))
        var shown: UiElement? = null
        runTest { shown = mainPort(host).snapshot().elements.single { it.role == ElementRole.INPUT } }
        return checkNotNull(shown)
    }

    private fun AccessibilityNodeInfo.labelledBy(said: String) =
        shadowOf(this).setLabeledBy(node("android.widget.TextView", Rect(100, 400, 900, 480)) { text = said })

    @Test
    fun aFieldTakesTheFirstNameThereIs() {
        val names =
            listOf(
                shown {
                    contentDescription = "description"
                    supplementalDescription = "supplement"
                },
                shown {
                    labelledBy("label")
                    supplementalDescription = "supplement"
                },
                shown {
                    contentDescription = "description"
                    labelledBy("label")
                },
                shown {
                    contentDescription = " "
                    labelledBy(" ")
                    supplementalDescription = " supplement\n"
                },
                shown { supplementalDescription = " \n" },
                shown {},
            ).map { it.name }

        assertEquals(listOf("description", "label", "description", "supplement", null, null), names)
    }

    @Test
    fun itsHintStaysItsHint() {
        val shown =
            shown {
                supplementalDescription = "Subject"
                hintText = "optional"
            }

        assertEquals("Subject" to "optional", shown.name to shown.hint)
    }

    @Test
    fun aPasswordFieldHasItsNameAndNoValue() {
        val shown =
            shown {
                text = "••••"
                isPassword = true
                supplementalDescription = "登录密码"
            }

        assertEquals(Triple("登录密码", null, true), Triple(shown.name, shown.value, shown.secret))
    }

    @Test
    fun onlyATextFieldIsNamedByIt() {
        host.show(
            button("Send", Rect(100, 500, 900, 600)).apply { supplementalDescription = "Search" },
            node("android.view.View", Rect(100, 700, 900, 800)) {
                isClickable = true
                supplementalDescription = "Search"
            },
        )
        var names: List<String?> = emptyList()
        runTest { names = mainPort(host).snapshot().elements.map { it.name } }

        assertEquals(listOf("Send"), names.filterNotNull())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class) // TestCoroutineScheduler.timeSource
    fun aLongOneIsCutWithTheDigestOfAllOfIt() =
        runTest {
            val key = TextDigests(ByteArray(32) { 7 })
            val port =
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
            val said = "测".repeat(510) + "结尾"
            host.show(field { supplementalDescription = said })

            val shot = port.snapshot()

            val shown = shot.elements.single { it.role == ElementRole.INPUT }
            assertEquals(said.take(500) + "…", shown.name)
            assertEquals(mapOf(shown.ref to CutText(name = key.of(said))), shot.cut)
        }

    @Test
    fun aFieldOfAnotherNameIsAnotherField() =
        runTest {
            val port = mainPort(host)
            val refs =
                listOf("Subject", "Subject", "Message").map { said ->
                    host.show(field { supplementalDescription = said })
                    port
                        .snapshot()
                        .elements
                        .single { it.role == ElementRole.INPUT }
                        .ref
                }

            assertEquals(refs[0], refs[1])
            assertNotEquals(refs[1], refs[2])
        }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun beforeApi36AFieldWithoutAnotherNameHasNone() {
        assertEquals(null, shown {}.name)
    }
}
