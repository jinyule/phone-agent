package dev.phoneagent.core.screen

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.snapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** [ScreenSnapshot.packageActivity] is for the policy alone: nothing the model reads shows it. */
class PackageActivityTest {
    private val formatter = ScreenFormatter(lexicon = Screens.LEXICON)
    private val analyzer = ScreenAnalyzer()
    private val owner = "com.tencent.mm.ui.SettingsUI"

    private val before =
        snapshot("s1", listOf(el("e1", ElementRole.BUTTON, "返回", box(0, 40, 80, 100), setOf(ElementState.CLICKABLE))))
            .copy(activity = null)
    private val after =
        snapshot(
            "s2",
            before.elements + el("e2", ElementRole.TEXT, "确定要退出吗？", box(100, 400, 900, 450)),
        ).copy(activity = null)

    private fun ScreenSnapshot.owned() = copy(packageActivity = owner)

    @Test
    fun `a page reads the same with and without the package's activity, at every detail and withheld`() {
        for (detail in SnapshotDetail.entries) {
            assertEquals(formatter.page(after, detail), formatter.page(after.owned(), detail), "$detail")
        }
        val withheld = after.copy(flags = setOf(ScreenFlag.WITHHELD))
        assertEquals(
            formatter.page(withheld, SnapshotDetail.BRIEF),
            formatter.page(withheld.owned(), SnapshotDetail.BRIEF),
        )
    }

    @Test
    fun `what an action's result says of its screen is the same with and without the package's activity`() {
        fun said(
            from: ScreenSnapshot,
            to: ScreenSnapshot,
        ) = formatter.afterAction(ActionOutcome(Status.Ok, Effect.CHANGED, to, analyzer.diff(from, to)), from.id)

        val plain = said(before, after)
        assertEquals(plain, said(before.owned(), after.owned()))
        assertEquals(plain, said(before, after.owned()))
        assertEquals(analyzer.diff(before, after), analyzer.diff(before.owned(), after.owned()))
        // No diff: the whole page.
        assertEquals(
            formatter.afterAction(ActionOutcome(Status.Ok, Effect.NEW_APP, after), null),
            formatter.afterAction(ActionOutcome(Status.Ok, Effect.NEW_APP, after.owned()), null),
        )
    }

    @Test
    fun `the package's activity is written only when there is one, and read back`() {
        val json = Json { encodeDefaults = true }
        val plain = json.encodeToJsonElement(serializer<ScreenSnapshot>(), after).jsonObject
        assertFalse("packageActivity" in plain)
        val owned = json.encodeToJsonElement(serializer<ScreenSnapshot>(), after.owned()).jsonObject
        assertEquals(JsonPrimitive(owner), owned["packageActivity"])
        assertEquals(JsonObject(plain + ("packageActivity" to JsonPrimitive(owner))), owned)
        assertEquals(after.owned(), json.decodeFromJsonElement(serializer<ScreenSnapshot>(), owned))
        assertEquals(after, json.decodeFromJsonElement(serializer<ScreenSnapshot>(), plain))
    }
}
