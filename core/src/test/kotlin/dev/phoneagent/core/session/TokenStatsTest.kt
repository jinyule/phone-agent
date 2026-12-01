package dev.phoneagent.core.session

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.testing.TEST_WIRE
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/** [tokenStats]: per key, what the requests of a log cost (phase1 §3.9 rule 5). */
class TokenStatsTest {
    private val anthropic = ProviderId("anthropic")
    private val opus = ModelId("claude-opus-5-5")
    private val haiku = ModelId("claude-haiku-5-5")
    private val gateway = ProviderId("gateway")
    private val luna = ModelId("gpt-6-luna")
    private val opus5 = ModelId("claude-opus-5")
    private val opus48 = ModelId("claude-opus-4-8")

    private fun main(
        provider: ProviderId = anthropic,
        model: ModelId = opus,
    ) = TokenStatsKey(RequestKind.MAIN, provider, model)

    private fun side(model: ModelId) = TokenStatsKey(RequestKind.SIDE, anthropic, model)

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

    private fun reply(
        usage: Usage?,
        metadata: String? = null,
        attempt: Int = 1,
        provider: ProviderId = anthropic,
        model: ModelId = opus,
    ) = AssistantMessage(
        attempt,
        provider,
        model,
        listOf(Part.Text("好")),
        StopReason.END_TURN,
        usage,
        providerMetadata = metadata?.let(::json),
    )

    /** The prefix the user saw of attempt [attempt] before it was cut. */
    private fun cut(attempt: Int) =
        AssistantMessage(attempt, anthropic, opus, listOf(Part.Text("正在")), stopReason = null, interrupted = true)

    private fun failure(attempt: Int) = AssistantAttempt(attempt, ModelErrorKind.SERVER, "server error 503", 503)

    private fun sideCall(model: ModelId) =
        SideRequest(
            ModelRole.VISION,
            anthropic,
            model,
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

    private fun answered(
        usage: Usage?,
        metadata: String? = null,
    ) = SideResponse(
        SideOutcome.Completed(
            ChatResponse(listOf(Part.Text("一个聊天页")), StopReason.END_TURN, usage, metadata?.let(::json)),
        ),
    )

    private val sideFailed = SideResponse(SideOutcome.Failed(ModelErrorKind.SERVER, "server error 503", 503))

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    /** [events] as a log from seq 1; each `side/response` answers the latest `side/request` still open. */
    private fun log(vararg events: SessionEvent): List<SessionRecord> {
        val open = ArrayDeque<Long>()
        return events.mapIndexed { index, event ->
            val seq = index + 1L
            if (event is SideRequest) open.addLast(seq)
            val sources = if (event is SideResponse) listOfNotNull(open.removeLastOrNull()) else emptyList()
            SessionRecord(seq, 0, event, sources = sources)
        }
    }

    private fun stats(vararg events: SessionEvent) = tokenStats(log(*events))

    @Test
    fun `complete replies are summed per provider and model, in the order the keys first appear`() {
        val stats =
            stats(
                header(),
                reply(Usage(1000, 50, cacheReadTokens = 800, cacheWriteTokens = 100, reasoningTokens = 20)),
                header(gateway, luna),
                reply(Usage(500, 10), provider = gateway, model = luna),
                header(),
                reply(Usage(3000, 70, cacheReadTokens = 1200), attempt = 2),
            )
        assertEquals(listOf(main(), main(gateway, luna)), stats.keys.toList())
        assertEquals(
            mapOf(
                main() to
                    TokenTally(
                        reported = 2,
                        inputTokens = 4000,
                        outputTokens = 120,
                        cacheReadTokens = 2000,
                        cacheWriteTokens = 100,
                        reasoningTokens = 20,
                    ),
                main(gateway, luna) to TokenTally(reported = 1, inputTokens = 500, outputTokens = 10),
            ),
            stats,
        )
        assertEquals(0.5, stats.getValue(main()).cacheHitRate)
        assertEquals(2, stats.getValue(main()).requests)
    }

    @Test
    fun `the hit rate is cache reads over input, and null when no reply reported input`() {
        assertEquals(0.8, TokenTally(reported = 1, inputTokens = 1000, cacheReadTokens = 800).cacheHitRate)
        assertEquals(0.0, TokenTally(reported = 1, inputTokens = 1000).cacheHitRate)
        assertNull(TokenTally().cacheHitRate)
        assertNull(stats(header(), reply(null), cut(2)).getValue(main()).cacheHitRate, "nothing reported")
        assertNull(stats(header(), reply(Usage(0, 0))).getValue(main()).cacheHitRate, "reported, but no input")
    }

    @Test
    fun `requests without usage are counted apart, not as zero-token replies`() {
        val stats =
            stats(
                header(),
                reply(null),
                cut(1),
                UserMessage(UserMessageKind.USER, listOf(Part.Text("换个说法"))),
                cut(2),
                failure(2),
                failure(3),
                cut(4),
                failure(5),
                reply(Usage(100, 10, cacheReadTokens = 50), attempt = 6),
            )
        val tally = stats.getValue(main())
        assertEquals(
            TokenTally(
                reported = 1,
                unreported = 1,
                interrupted = 2,
                failed = 3,
                inputTokens = 100,
                outputTokens = 10,
                cacheReadTokens = 50,
            ),
            tally,
        )
        assertEquals(7, tally.requests)
        assertEquals(0.5, tally.cacheHitRate)
    }

    @Test
    fun `a cut prefix waits for the next main-request record, whatever comes between`() {
        val requests =
            listOf(
                listOf(cut(1)),
                listOf(failure(1)),
                listOf(cut(2)),
                listOf(failure(3)),
                listOf(cut(4)),
                listOf(reply(Usage(100, 10), attempt = 5)),
                listOf(cut(6)),
            )
        val between =
            listOf(
                UserMessage(UserMessageKind.USER, listOf(Part.Text("等等"))),
                header(),
                sideCall(haiku),
                answered(Usage(10, 1)),
            )
        val close = stats(header(), *requests.flatten().toTypedArray())
        val apart = stats(header(), *requests.flatMap { it + between }.toTypedArray())
        val expected = TokenTally(reported = 1, interrupted = 3, failed = 2, inputTokens = 100, outputTokens = 10)
        assertEquals(expected, close.getValue(main()), "one right after the other")
        assertEquals(expected, apart.getValue(main()), "other records between")
    }

    @Test
    fun `a cut prefix is settled at the next step, whose attempts are numbered from 1 again`() {
        val failedNextStep =
            stats(
                TurnStarted(1),
                header(),
                StepStarted(1, 1),
                cut(1),
                StepEnded(1, 1, StepOutcome.CANCELLED),
                StepStarted(1, 2),
                failure(1),
            )
        assertEquals(mapOf(main() to TokenTally(interrupted = 1, failed = 1)), failedNextStep, "the next step")
        val failedNextTurn =
            stats(
                TurnStarted(1),
                header(),
                StepStarted(1, 1),
                cut(1),
                StepEnded(1, 1, StepOutcome.FAILED),
                TurnEnded(1, TurnEndReason.FAILED),
                TurnStarted(2),
                StepStarted(2, 1),
                failure(1),
            )
        assertEquals(mapOf(main() to TokenTally(interrupted = 1, failed = 1)), failedNextTurn, "the next turn")
        // claude-c-r3 S-1: any number, not only 1, starts over at the next step.
        val secondNextTurn =
            stats(
                TurnStarted(1),
                header(),
                StepStarted(1, 1),
                cut(2),
                StepEnded(1, 1, StepOutcome.CANCELLED),
                TurnEnded(1, TurnEndReason.STOPPED),
                SessionResumed(0),
                TurnStarted(2),
                StepStarted(2, 1),
                failure(2),
            )
        assertEquals(
            mapOf(main() to TokenTally(interrupted = 1, failed = 1)),
            secondNextTurn,
            "attempt 2 of the next turn",
        )
    }

    @Test
    fun `a failed attempt is keyed by the latest header, and one before any header is not counted`() {
        val stats = stats(failure(1), header(), header(gateway, luna), failure(1))
        assertEquals(mapOf(main(gateway, luna) to TokenTally(failed = 1)), stats)
    }

    @Test
    fun `side requests are counted apart from the main conversation`() {
        val stats =
            stats(
                header(),
                reply(Usage(1000, 10)),
                sideCall(opus),
                answered(Usage(300, 5, cacheReadTokens = 100, reasoningTokens = 2)),
                sideCall(haiku),
                sideFailed,
                sideCall(haiku),
                sideCall(opus),
                answered(null),
            )
        assertEquals(
            mapOf(
                main() to TokenTally(reported = 1, inputTokens = 1000, outputTokens = 10),
                side(opus) to
                    TokenTally(
                        reported = 1,
                        unreported = 1,
                        inputTokens = 300,
                        outputTokens = 5,
                        cacheReadTokens = 100,
                        reasoningTokens = 2,
                    ),
                side(haiku) to TokenTally(interrupted = 1, failed = 1),
            ),
            stats,
        )
    }

    @Test
    fun `a side request still open when the process died is not counted, like a main request`() {
        val stats =
            stats(
                header(),
                sideCall(opus),
                answered(Usage(300, 5)),
                sideCall(haiku),
                SessionResumed(0),
                reply(Usage(1000, 10)),
                sideCall(opus),
            )
        assertEquals(
            mapOf(
                side(opus) to TokenTally(reported = 1, interrupted = 1, inputTokens = 300, outputTokens = 5),
                main() to TokenTally(reported = 1, inputTokens = 1000, outputTokens = 10),
            ),
            stats,
        )
    }

    @Test
    fun `a side response counts for the request its source names, not the latest one still open`() {
        val records =
            listOf(
                SessionRecord(1, 0, sideCall(opus)),
                SessionRecord(2, 0, sideCall(haiku)),
                SessionRecord(3, 0, answered(Usage(300, 5)), sources = listOf(1)),
            )
        assertEquals(
            mapOf(
                side(opus) to TokenTally(reported = 1, inputTokens = 300, outputTokens = 5),
                side(haiku) to TokenTally(interrupted = 1),
            ),
            tokenStats(records),
        )
    }

    @Test
    fun `a side response whose request is not in the records is not counted`() {
        val records =
            listOf(
                SessionRecord(1, 0, answered(Usage(10, 1)), sources = listOf(99)),
                SessionRecord(2, 0, answered(Usage(10, 1))),
            )
        assertEquals(emptyMap<TokenStatsKey, TokenTally>(), tokenStats(records))
    }

    @Test
    fun `compaction rounds come from usage_iterations and stay apart from the top-level usage`() {
        val iterations =
            """{"usage_iterations":[
              {"type":"compaction","input_tokens":180000,"cache_read_input_tokens":20000,"output_tokens":3500},
              {"type":"compaction","input_tokens":1000,"cache_creation_input_tokens":null,"output_tokens":500},
              {"type":"message","input_tokens":23000,"output_tokens":1000}
            ]}"""
        val sideRound = """{"type":"compaction","input_tokens":7,"output_tokens":3,"cache_creation_input_tokens":4}"""
        val stats =
            stats(
                header(),
                reply(Usage(1000, 50), iterations),
                reply(null, """{"usage_iterations":[{"type":"compaction","input_tokens":10,"output_tokens":2}]}"""),
                sideCall(haiku),
                answered(Usage(5, 1), """{"usage_iterations":[$sideRound]}"""),
            )
        assertEquals(
            mapOf(
                main() to
                    TokenTally(
                        reported = 1,
                        unreported = 1,
                        inputTokens = 1000,
                        outputTokens = 50,
                        compactionInputTokens = 201_010,
                        compactionOutputTokens = 4002,
                    ),
                side(haiku) to
                    TokenTally(
                        reported = 1,
                        inputTokens = 5,
                        outputTokens = 1,
                        compactionInputTokens = 11,
                        compactionOutputTokens = 3,
                    ),
            ),
            stats,
        )
    }

    @Test
    fun `without a recorded fallback a reply stays under the model the request named, whatever served_model says`() {
        // An alias asked for: the server names the dated model, and sums every non-compaction round on top.
        val dated =
            """{"requested_model":"claude-opus-5-5","served_model":"claude-opus-5-5-20261101","usage_iterations":[
              {"type":"message","model":"claude-opus-5-5-20261101","input_tokens":4,"output_tokens":1},
              {"type":"message","model":"claude-opus-5-5-20261101","input_tokens":6,"output_tokens":1}
            ]}"""
        val stats = stats(header(), reply(Usage(10, 2), dated), failure(2))
        assertEquals(mapOf(main() to TokenTally(reported = 1, failed = 1, inputTokens = 10, outputTokens = 2)), stats)
    }

    @Test
    fun `a reply a fallback served counts for the model that served it, the declined rounds apart`() {
        val twice =
            """{"requested_model":"claude-opus-5-5","served_model":"claude-opus-4-8","usage_iterations":[
              {"type":"compaction","input_tokens":100,"output_tokens":7},
              {"type":"message","model":"claude-opus-5-5-20261101","input_tokens":25,"output_tokens":10},
              {"type":"fallback_message","model":"claude-opus-5","input_tokens":26,"cache_read_input_tokens":4,"output_tokens":11},
              {"type":"fallback_message","model":"claude-opus-4-8","input_tokens":27,"output_tokens":12}
            ],"fallbacks":[{"type":"fallback"},{"type":"fallback"}]}"""
        val stats = stats(header(), reply(Usage(27, 12), twice))
        assertEquals(listOf(main(model = opus48), main(), main(model = opus5)), stats.keys.toList())
        assertEquals(
            mapOf(
                main(model = opus48) to
                    TokenTally(
                        reported = 1,
                        inputTokens = 27,
                        outputTokens = 12,
                        compactionInputTokens = 100,
                        compactionOutputTokens = 7,
                    ),
                main() to TokenTally(declinedRounds = 1, declinedInputTokens = 25, declinedOutputTokens = 10),
                main(model = opus5) to
                    TokenTally(declinedRounds = 1, declinedInputTokens = 30, declinedOutputTokens = 11),
            ),
            stats,
        )
        assertEquals(0, stats.getValue(main()).requests, "declined rounds are not requests")
    }

    @Test
    fun `a fallback is recorded by a fallbacks block or by a fallback_message round`() {
        val served = main(model = opus5) to TokenTally(reported = 1, inputTokens = 5, outputTokens = 1)
        val recorded =
            listOf(
                // A fallback before any output: the block, no usage_iterations.
                """{"served_model":"claude-opus-5","fallbacks":[{"type":"fallback"}]}""",
                // A turn routed to the fallback model at once: the round, no block.
                """{"served_model":"claude-opus-5","usage_iterations":[""" +
                    """{"type":"fallback_message","model":"claude-opus-5","input_tokens":5,"output_tokens":1}]}""",
            )
        for (metadata in recorded) assertEquals(mapOf(served), stats(header(), reply(Usage(5, 1), metadata)), metadata)
        val none = """{"served_model":"claude-opus-5","fallbacks":null}"""
        assertEquals(setOf(main()), stats(header(), reply(Usage(5, 1), none)).keys, "fallbacks null records none")
    }

    @Test
    fun `a fallback whose rounds or served model cannot be read counts as unreadable`() {
        val round = """{"type":"fallback_message","model":"claude-opus-4-8","input_tokens":5,"output_tokens":1}"""
        val compaction = """{"type":"compaction","input_tokens":100,"output_tokens":7}"""
        val served = """"served_model":"claude-opus-4-8""""
        val block = """"fallbacks":[{"type":"fallback"}]"""
        // Each case: why, the metadata, the key the reply counts under. Nothing of an unreadable
        // usage_iterations counts, its compaction rounds included.
        val cases =
            listOf(
                Triple(
                    "a declined fallback_message without a model",
                    """{$served,"usage_iterations":[$compaction,""" +
                        """{"type":"fallback_message","input_tokens":1,"output_tokens":1},$round]}""",
                    opus48,
                ),
                Triple(
                    "a declined round without output",
                    """{$served,"usage_iterations":[$compaction,{"type":"message","input_tokens":1},$round]}""",
                    opus48,
                ),
                Triple("served_model not a string", """{"served_model":5,$block}""", opus),
                Triple("served_model blank", """{"served_model":" ",$block}""", opus),
            )
        for ((case, metadata, model) in cases) {
            assertEquals(
                mapOf(
                    main(model = model) to
                        TokenTally(reported = 1, inputTokens = 5, outputTokens = 1, unreadableMetadata = 1),
                ),
                stats(header(), reply(Usage(5, 1), metadata)),
                case,
            )
        }
    }

    @Test
    fun `a fallback whose last round is not a fallback_message of served_model declines nothing`() {
        val compaction = """{"type":"compaction","input_tokens":100,"output_tokens":7}"""
        val message = """{"type":"message","input_tokens":3,"output_tokens":1}"""
        val namedMessage = """{"type":"message","model":"claude-opus-4-8","input_tokens":3,"output_tokens":1}"""
        val toOpus5 = """{"type":"fallback_message","model":"claude-opus-5","input_tokens":5,"output_tokens":1}"""
        val block = """"fallbacks":[{"type":"fallback"}]"""
        // Each case: why, the metadata, the key the reply counts under. The rounds are readable, so
        // the compaction still counts; only the declined rounds are not guessed.
        val cases =
            listOf(
                Triple(
                    "the last fallback_message is another model's",
                    """{"served_model":"claude-opus-4-8","usage_iterations":[$compaction,$message,$toOpus5]}""",
                    opus48,
                ),
                Triple(
                    "the last round is a message, even one naming served_model",
                    """{"served_model":"claude-opus-4-8",$block,""" +
                        """"usage_iterations":[$compaction,$message,$namedMessage]}""",
                    opus48,
                ),
                Triple(
                    "no served_model",
                    """{"usage_iterations":[$compaction,$message,$toOpus5]}""",
                    opus,
                ),
                Triple(
                    "no served_model, and the last round a message",
                    """{$block,"usage_iterations":[$compaction,$message,$message]}""",
                    opus,
                ),
            )
        val served =
            TokenTally(
                reported = 1,
                inputTokens = 5,
                outputTokens = 1,
                compactionInputTokens = 100,
                compactionOutputTokens = 7,
            )
        // Every case checked, so each one that fails is reported.
        assertAll(
            cases.map { (case, metadata, model) ->
                {
                    val stats = stats(header(), reply(Usage(5, 1), metadata))
                    assertEquals(mapOf(main(model = model) to served), stats, case)
                }
            },
        )
    }

    @Test
    fun `a side reply a fallback served counts like a main one`() {
        val metadata =
            """{"served_model":"claude-opus-5","usage_iterations":[""" +
                """{"type":"message","input_tokens":3,"output_tokens":1},""" +
                """{"type":"fallback_message","model":"claude-opus-5","input_tokens":5,"output_tokens":2}]}"""
        assertEquals(
            mapOf(
                side(opus5) to TokenTally(reported = 1, inputTokens = 5, outputTokens = 2),
                side(haiku) to TokenTally(declinedRounds = 1, declinedInputTokens = 3, declinedOutputTokens = 1),
            ),
            stats(sideCall(haiku), answered(Usage(5, 2), metadata)),
        )
    }

    @Test
    fun `usage_iterations out of shape count as unreadable, add nothing and leave the reply counted`() {
        val compaction = """"type":"compaction""""
        val cases =
            mapOf(
                "not an array" to """{$compaction,"input_tokens":1,"output_tokens":1}""",
                "an entry that is not an object" to """[1]""",
                "an entry without a type" to """[{"input_tokens":1,"output_tokens":1}]""",
                "a type that is not a string" to """[{"type":1,"input_tokens":1,"output_tokens":1}]""",
                "no input" to """[{$compaction,"output_tokens":1}]""",
                "no output" to """[{$compaction,"input_tokens":1}]""",
                "input null" to """[{$compaction,"input_tokens":null,"output_tokens":1}]""",
                "a negative count" to """[{$compaction,"input_tokens":-1,"output_tokens":1}]""",
                "a count in a string" to """[{$compaction,"input_tokens":"1","output_tokens":1}]""",
                "a fraction" to """[{$compaction,"input_tokens":1.5,"output_tokens":1}]""",
                "beyond Int" to """[{$compaction,"input_tokens":2147483648,"output_tokens":1}]""",
                "a bad cache read" to
                    """[{$compaction,"input_tokens":1,"output_tokens":1,"cache_read_input_tokens":"x"}]""",
                "a bad cache write" to
                    """[{$compaction,"input_tokens":1,"output_tokens":1,"cache_creation_input_tokens":-5}]""",
                "a good round before a bad one" to
                    """[{$compaction,"input_tokens":5,"output_tokens":5},""" +
                    """{$compaction,"input_tokens":-1,"output_tokens":1}]""",
            )
        val expected = TokenTally(reported = 1, inputTokens = 10, outputTokens = 1, unreadableMetadata = 1)
        val actual =
            cases.mapValues { (_, iterations) ->
                stats(header(), reply(Usage(10, 1), """{"usage_iterations":$iterations}""")).getValue(main())
            }
        assertEquals(cases.mapValues { expected }, actual)
    }

    @Test
    fun `usage_iterations null, empty or at the largest count are readable`() {
        val readable =
            listOf(
                """{"usage_iterations":null}""" to 0L,
                """{"usage_iterations":[]}""" to 0L,
                """{"usage_iterations":[{"type":"compaction","input_tokens":2147483647,"output_tokens":0}]}""" to
                    Int.MAX_VALUE.toLong(),
            )
        for ((metadata, input) in readable) {
            assertEquals(
                TokenTally(reported = 1, inputTokens = 10, outputTokens = 1, compactionInputTokens = input),
                stats(header(), reply(Usage(10, 1), metadata)).getValue(main()),
                metadata,
            )
        }
    }

    @Test
    fun `replies with a thinking_dropped transformation are counted once each`() {
        val dropped = """{"type":"thinking_dropped","path":"messages.1.content.0","reason":"prefix_binding_mismatch"}"""
        val stats =
            stats(
                header(),
                reply(Usage(10, 1), """{"input_transformations":[$dropped]}"""),
                reply(Usage(10, 1), """{"input_transformations":[{"type":"something_else"}]}"""),
                reply(Usage(10, 1), """{"input_transformations":[$dropped,$dropped]}"""),
                reply(Usage(10, 1), """{"input_transformations":"thinking_dropped"}"""),
                reply(Usage(10, 1), """{"input_transformations":[{"type":"thinking_dropped"}],"usage_iterations":7}"""),
                reply(Usage(10, 1), """{"input_transformations":{"type":"thinking_dropped"},"usage_iterations":7}"""),
                reply(Usage(10, 1), """{"id":"msg_1"}"""),
            )
        assertEquals(
            TokenTally(reported = 7, inputTokens = 70, outputTokens = 7, unreadableMetadata = 3, thinkingDropped = 3),
            stats.getValue(main()),
        )
    }

    @Test
    fun `sums go past the Int range`() {
        val big = Usage(Int.MAX_VALUE, Int.MAX_VALUE, cacheReadTokens = Int.MAX_VALUE, reasoningTokens = Int.MAX_VALUE)
        val twice = 2L * Int.MAX_VALUE
        assertEquals(
            TokenTally(
                reported = 2,
                inputTokens = twice,
                outputTokens = twice,
                cacheReadTokens = twice,
                reasoningTokens = twice,
            ),
            stats(header(), reply(big), reply(big)).getValue(main()),
        )
    }

    @Test
    fun `the sample log`() {
        val provider = SessionSamples.provider
        val model = SessionSamples.model
        assertEquals(
            mapOf(
                TokenStatsKey(RequestKind.SIDE, provider, model) to TokenTally(unreported = 1, failed = 1),
                TokenStatsKey(RequestKind.MAIN, provider, model) to
                    TokenTally(
                        reported = 1,
                        interrupted = 1,
                        failed = 1,
                        inputTokens = 1000,
                        outputTokens = 50,
                        cacheReadTokens = 800,
                        cacheWriteTokens = 100,
                        reasoningTokens = 20,
                    ),
            ),
            tokenStats(SessionSamples.records),
        )
    }
}
