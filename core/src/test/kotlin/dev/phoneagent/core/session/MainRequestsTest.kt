package dev.phoneagent.core.session

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.testing.TEST_WIRE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [mainRequests]: the main requests a log confirms, counted by [tokenStats]' rule. */
class MainRequestsTest {
    private val anthropic = ProviderId("anthropic")
    private val gateway = ProviderId("gateway")
    private val opus = ModelId("claude-opus-5-5")
    private val luna = ModelId("gpt-6-luna")

    private fun header(
        provider: ProviderId = anthropic,
        model: ModelId = opus,
    ) = RequestHeader(
        provider,
        model,
        ModelProtocol.ANTHROPIC_MESSAGES,
        TEST_WIRE,
        listOf(PromptBlock("identity", "You operate a phone.")),
        emptyList(),
        CacheLayout.NONE,
        ContextEditPolicy.ClientSide,
    )

    private fun reply(attempt: Int) =
        AssistantMessage(attempt, anthropic, opus, listOf(Part.Text("好")), StopReason.END_TURN)

    /** The prefix the user saw of attempt [attempt] before it was cut. */
    private fun cut(attempt: Int) =
        AssistantMessage(attempt, anthropic, opus, listOf(Part.Text("正在")), stopReason = null, interrupted = true)

    private fun failure(attempt: Int) = AssistantAttempt(attempt, ModelErrorKind.SERVER, "server error 503", 503)

    private val side =
        SideRequest(
            ModelRole.VISION,
            anthropic,
            opus,
            ModelProtocol.ANTHROPIC_MESSAGES,
            ChatRequest(
                system = listOf(PromptBlock("vision", "Describe the screen.")),
                tools = emptyList(),
                messages = listOf(Message(Role.USER, listOf(Part.Text("看图")))),
                wire = TEST_WIRE,
                cache = CacheLayout.NONE,
                maxOutputTokens = 256,
            ),
        )

    private val sideFailed = SideResponse(SideOutcome.Failed(ModelErrorKind.SERVER, "server error 503", 503))

    /** [events] as a log from seq 1; a `side/response` answers the `side/request` just before it. */
    private fun log(vararg events: SessionEvent): List<SessionRecord> =
        events.mapIndexed { index, event ->
            val seq = index + 1L
            SessionRecord(seq, 0, event, sources = if (event is SideResponse) listOf(seq - 1) else emptyList())
        }

    @Test
    fun `a cut prefix and the failed attempt after it are one request, a cut prefix alone one too`() {
        val records =
            log(
                header(),
                cut(1),
                failure(1),
                reply(2),
                StepStarted(1, 2),
                cut(1),
                StepStarted(1, 3),
                header(gateway, luna),
                failure(1),
            )
        assertEquals(4, mainRequests(records))
    }

    @Test
    fun `side requests are not main ones, and an empty log has none`() {
        assertEquals(1, mainRequests(log(header(), reply(1), side, sideFailed)))
        assertEquals(0, mainRequests(log(side, sideFailed)))
        assertEquals(0, mainRequests(emptyList()))
    }
}
