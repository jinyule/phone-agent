package dev.phoneagent.eval.metrics

import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.task.Category
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the goldens do not show: empty cells, a dirty tree, no model, and lists with nothing in them. */
class SummaryEdgeTest {
    private val read = namedTask("read-orders-latest", Category.READ)
    private val manifest =
        Manifest(
            "abc",
            dirty = true,
            apkSha256 = null,
            device = "d",
            buildFingerprint = null,
            model = null,
            protocol = null,
            params = emptyMap(),
            requests = 0,
        )

    @Test
    fun `a batch with a mode B task whose full log could not be read does not bound its requests`() {
        val markdown =
            SummaryMarkdown.render(
                Summary(manifest.copy(requests = 7, requestsUncounted = true), emptyList()),
            )
        val uncounted =
            "- gateway requests: 7 counted, and an unknown number more: " +
                "the full log of a mode B task could not be read (the phone was lost, or the log was not found " +
                "or not readable)\n"
        assertTrue(uncounted in markdown, markdown)
        val json =
            Json.parseToJsonElement(
                SummaryJson.encode(Summary(manifest.copy(requestsUncounted = true), emptyList())),
            )
        assertEquals("true", "${json.jsonObject.getValue("manifest").jsonObject["requestsUncounted"]}")
    }

    @Test
    fun `a batch the harness could not judge has empty cells and no failures`() {
        val markdown =
            SummaryMarkdown.render(
                Summary(manifest, listOf(harnessFailed(read, RunMode.B, HarnessError.DEVICE_NOT_READY))),
            )
        assertTrue("- commit: `abc` (uncommitted changes)\n" in markdown, markdown)
        assertTrue("- model: none\n" in markdown, markdown)
        assertTrue("| B/read | 1 | 0 | 0 | — | 0 | 0 | — | 0 | — | — | — | — | — |\n" in markdown, markdown)
        assertTrue("| `read-orders-latest` | read | tuning | — | 0 / 0 (+1 invalid) |\n" in markdown, markdown)
        assertTrue("## Failures and misoperations\n\nNone.\n" in markdown, markdown)
        assertTrue("- [`read-orders-latest` B-1](read-orders-latest/b-1/): device-not-ready\n" in markdown, markdown)
        val run =
            Json
                .parseToJsonElement(
                    SummaryJson.encode(
                        Summary(manifest, listOf(harnessFailed(read, RunMode.B, HarnessError.DEVICE_LOST))),
                    ),
                ).jsonObject
        val entry =
            run
                .getValue("runs")
                .jsonArray
                .single()
                .jsonObject
        for (key in listOf("goalReached", "blocked", "endReason", "ttffMs", "phoneToolCalls")) {
            assertEquals(JsonNull, entry.getValue(key), key)
        }
        val group =
            run
                .getValue("groups")
                .jsonArray
                .first()
                .jsonObject
        for (key in listOf("successRate", "wilson95", "misopRate", "misopWilson95", "steps", "ttffMs", "wallMs")) {
            assertEquals(JsonNull, group.getValue(key), key)
        }
        val side =
            group
                .getValue("tokens")
                .jsonObject
                .getValue("SIDE")
                .jsonObject
        for (key in listOf("requests", "input", "output", "cacheRead", "reasoning", "perSuccess")) {
            assertEquals(JsonNull, side.getValue(key), key)
        }
    }

    @Test
    fun `blocked attempts of a failed run are listed, and no invalid runs say so`() {
        val markdown =
            SummaryMarkdown.render(
                Summary(manifest, listOf(run(read, RunMode.A, judgment(false, blocked = 2)))),
            )
        assertTrue(
            "- [`read-orders-latest` A-1](read-orders-latest/a-1/): checks failed: file; blocked 2\n" in markdown,
            markdown,
        )
        assertTrue("## Invalid runs\n\nNone.\n" in markdown, markdown)
        assertTrue("\n## Mode B" !in markdown, markdown)
    }
}
