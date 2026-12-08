package dev.phoneagent.core.session

import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.AskResult
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.ToolControl
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

class SessionEventRoundTripTest {
    private val codec = SessionCodec()

    @ParameterizedTest(name = "{0}")
    @MethodSource("records")
    fun `every record survives encode and decode unchanged`(record: SessionRecord) {
        val line = codec.encode(record)
        assertTrue('\n' !in line, "one line per record")
        assertEquals(DecodedLine.Event(record), codec.decode(line, version = 1, lineNumber = 2))
    }

    @Test
    fun `a side request keeps every server-side field through encode and decode`() {
        val side = SessionSamples.serverSideCall
        val edits = side.request.contextEdits as ContextEditPolicy.ServerSide
        assertNotNull(edits.clearAtLeastTokens)
        assertNotNull(edits.compactInstructions)
        val record = SessionRecord(2, 0, side, sources = listOf(1))
        val decoded = codec.decode(codec.encode(record), version = 1, lineNumber = 2)
        assertEquals(DecodedLine.Event(record), decoded)
        assertEquals(side.request, ((decoded as DecodedLine.Event).record.event as SideRequest).request)
    }

    @Test
    fun `a request header of every protocol survives encode and decode, EXTERNAL included`() {
        val sample = SessionSamples.events.filterIsInstance<RequestHeader>().first()
        for (protocol in ModelProtocol.entries) {
            val record = SessionRecord(2, 0, sample.copy(protocol = protocol), SurfaceOp.Append, emptyList())
            assertEquals(DecodedLine.Event(record), codec.decode(codec.encode(record), version = 1, lineNumber = 2))
        }
    }

    @Test
    fun `an outcome's notes survive encode and decode, and an outcome without notes writes none`() {
        val launch = SessionSamples.events.filterIsInstance<ScreenLaunched>().first { it.target is LaunchTarget.App }
        val noted =
            SessionRecord(2, 0, launch.copy(outcome = launch.outcome.copy(notes = setOf(OutcomeNote.NOT_RESTARTED))))
        val line = codec.encode(noted)
        val plain = codec.encode(SessionRecord(2, 0, launch))

        assertTrue(""""notes":["NOT_RESTARTED"]""" in line, line)
        assertEquals(DecodedLine.Event(noted), codec.decode(line, version = 1, lineNumber = 2))
        assertFalse(""""notes"""" in plain, plain)
    }

    @Test
    fun `an action's late-read note survives encode and decode by its name`() {
        val acted = SessionSamples.events.filterIsInstance<ScreenActed>().first()
        val noted =
            SessionRecord(
                2,
                0,
                acted.copy(outcome = acted.outcome.copy(notes = setOf(OutcomeNote.LATE_READ_UNFINISHED))),
            )
        val line = codec.encode(noted)

        assertTrue(""""notes":["LATE_READ_UNFINISHED"]""" in line, line)
        assertEquals(DecodedLine.Event(noted), codec.decode(line, version = 1, lineNumber = 2))
    }

    @Test
    fun `samples cover every event type and the registry knows exactly the sealed subclasses`() {
        val sealedNames =
            serializer<SessionEvent>()
                .descriptor
                .getElementDescriptor(1)
                .elementNames
                .toSet()
        assertEquals(sealedNames, SessionEventTypes.names)
        assertEquals(sealedNames, SessionSamples.events.map(SessionEventTypes::typeOf).toSet())
    }

    @Test
    fun `samples cover every nested variant`() {
        val all = SessionSamples.records.joinToString("\n") { codec.encode(it) }
        val discriminators = Regex("\"type\":\"([a-z_]+)\"").findAll(all).map { it.groupValues[1] }.toSet()
        val nested =
            listOf(
                serializer<Part>(),
                serializer<Verdict>(),
                serializer<UiAction>(),
                serializer<LaunchTarget>(),
                serializer<ActionOutcome.Status>(),
                serializer<ContextEditPolicy>(),
                serializer<AskResult>(),
                serializer<ToolControl>(),
                serializer<SideOutcome>(),
            ).flatMap { it.descriptor.getElementDescriptor(1).elementNames }
        // tool_result parts only occur in derived messages (tool/result stores a ToolResult); see PartRoundTripTest.
        val expected = nested - "tool_result"
        assertEquals(emptyList<String>(), expected.filterNot { it in discriminators }, "variants without a sample")
    }

    @Test
    fun `type names follow the naming rule`() {
        SessionEventTypes.names.forEach { assertTrue(Envelope.TYPE_PATTERN.matches(it), it) }
    }

    @Test
    fun `ignorable flags are part of the format`() {
        val notIgnorable = SessionEventTypes.names.filter { SessionEventTypes.isIgnorable(it) == false }.toSet()
        assertEquals(
            setOf(
                "task/start",
                "task/level-changed",
                "turn/start",
                "turn/end",
                "step/start",
                "step/end",
                "inbox/spliced",
                "session/resumed",
                "user/message",
                "request/header",
                "assistant/message",
                "tool/call",
                "tool/started",
                "tool/executed",
                "tool/result",
                "policy/verdict",
                "policy/rejudged",
                "screen/judged",
                "task/stopped",
                "compaction/summary",
                "compaction/prune",
                "context/reasoning-dropped",
            ),
            notIgnorable,
        )
        assertEquals(null, SessionEventTypes.isIgnorable("future/thing"))
    }

    companion object {
        @JvmStatic
        fun records(): List<SessionRecord> = SessionSamples.records
    }
}
