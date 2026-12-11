package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialKind
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.WireProfile
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.json
import dev.phoneagent.core.model.openai.Kit.next
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.Executable

/**
 * ChatGPT plan requests put their function tools in one namespace (Sign in with ChatGPT, "Preview
 * limitations": group function tools in namespaces), under mapping version 2; every other
 * credential keeps version 1. Logged snapshots of both versions are sent again as they were
 * logged, a plan snapshot of version 1 is not, and a plan reply's calls must name the namespace
 * or none wherever they show up.
 */
class PlanNamespaceTest {
    @StartStop
    private val server = Kit.server()

    private fun model(
        credential: Credential,
        keys: Keys = Keys("plan-token"),
    ): ChatModel {
        val profile = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = credential)
        return Kit
            .adapters(
                keys,
                planBase = server.base(),
            ).unprobed(profile, Kit.MODEL, Kit.capabilities(), Kit.blobs())
    }

    /**
     * A reply with one `get_weather` call, streamed as added, done and in the final output; [added],
     * [done] and [final] are the JSON written after `"namespace":` in that copy, or no namespace.
     */
    private fun call(
        added: String? = null,
        done: String? = null,
        final: String? = null,
    ): String {
        fun item(
            status: String,
            namespace: String?,
            arguments: Boolean,
        ) = "{\"id\":\"fc_1\",\"type\":\"function_call\",\"status\":\"$status\",\"call_id\":\"call_1\"," +
            "\"name\":\"get_weather\"" + namespace?.let { ",\"namespace\":$it" }.orEmpty() +
            (if (arguments) ",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"" else "") + "}"
        val started = item("in_progress", added, false)
        return Kit.sse(
            "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":$started}",
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":${item("completed", done, true)}}",
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[" +
                item("completed", final, true) + "]}}",
        )
    }

    @Test
    fun `a plan snapshot has mapping version 2, every other one version 1`() {
        assertEquals(PLAN_MAPPING_VERSION, model(Kit.PLAN).prepare(null).wire.mappingVersion)
        assertEquals(OPENAI_MAPPING_VERSION, model(Kit.KEY).prepare(null).wire.mappingVersion)
        assertEquals(OPENAI_MAPPING_VERSION, model(Credential.None).prepare(null).wire.mappingVersion)
        assertEquals(2, PLAN_MAPPING_VERSION)
        assertEquals(1, OPENAI_MAPPING_VERSION)
    }

    /**
     * Two rounds resumed from a logged snapshot: the snapshot as `prepare` gives it today, then the
     * whole body of the first request and of the one after the call was answered. Every golden is
     * compared at the end, so one run writes all that differ.
     */
    @Test
    fun `logged snapshots of an API key and of a plan are sent again as they were logged`() =
        runTest {
            val goldens = mutableListOf<Pair<String, JsonElement>>()
            for ((case, credential) in listOf("key-v1" to Kit.KEY, "plan-v2" to Kit.PLAN)) {
                val model = model(credential)
                val prepared = model.prepare(null).wire
                val path = "golden/resume/$case.wire.json"
                goldens += path to Json.encodeToJsonElement(WireProfile.serializer(), prepared)
                // A missing snapshot fails in the comparison below.
                if (!Kit.wireExists(path)) continue
                val logged = Json.decodeFromString(WireProfile.serializer(), Kit.wire(path))
                assertEquals(prepared, logged, case)

                server.enqueueSse(call(added = "\"phoneagent\"", done = "\"phoneagent\"", final = "\"phoneagent\""))
                val reply = model.complete(Kit.request().copy(wire = logged)) {}
                assertEquals(listOf("get_weather"), reply.toolCalls.map { it.name }, case)
                goldens += "golden/resume/$case.round1.json" to server.next().json()

                server.enqueueSse(Kit.wire("openai-responses/text.sse"))
                val answer = Part.ToolResult(reply.toolCalls.single().id, listOf(Part.Text("Sunny.")), isError = false)
                val second =
                    Kit.request(
                        Kit.user("Weather in Paris?"),
                        Message(Role.ASSISTANT, reply.parts),
                        Message(Role.TOOL, listOf(answer)),
                    )
                model.complete(second.copy(wire = logged)) {}
                goldens += "golden/resume/$case.round2.json" to server.next().json()
            }
            assertAll(goldens.map { (path, json) -> Executable { Kit.assertGolden(path, json) } })
        }

    @Test
    fun `a plan snapshot of version 1 is read but not sent again`() =
        runTest {
            val logged = Json.decodeFromString(WireProfile.serializer(), Kit.wire("golden/resume/plan-v1.wire.json"))
            assertEquals(CredentialKind.CHATGPT_PLAN, logged.credential)
            assertEquals(1, logged.mappingVersion)
            val keys = Keys("plan-token")
            val error =
                assertThrows<ModelError.InvalidRequest> {
                    model(Kit.PLAN, keys).complete(Kit.request().copy(wire = logged)) {}
                }
            assertEquals("wire.mappingVersion", error.param)
            assertEquals(
                "invalid request (wire.mappingVersion): a ChatGPT plan request of mapping version 1 is not sent " +
                    "again: that version sent tools the plan does not run; start a new task",
                error.message,
            )
            assertEquals(emptyList<Any>(), keys.asked)
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `a snapshot of another mapping version or credential kind is refused before anything is sent`() =
        runTest {
            val plan = model(Kit.PLAN).prepare(null).wire
            val key = model(Kit.KEY).prepare(null).wire
            val refused =
                listOf(
                    Triple(Kit.PLAN, plan.copy(mappingVersion = 3), "maps version 2 for CHATGPT_PLAN, not 3"),
                    Triple(Kit.KEY, key.copy(mappingVersion = 2), "maps version 1 for API_KEY, not 2"),
                    Triple(Kit.KEY, plan, "the profile sends API_KEY, not CHATGPT_PLAN"),
                    Triple(Kit.PLAN, key, "the profile sends CHATGPT_PLAN, not API_KEY"),
                )
            for ((credential, wire, says) in refused) {
                val error =
                    assertThrows<ModelError.InvalidRequest>(says) {
                        model(credential).complete(Kit.request().copy(wire = wire)) {}
                    }
                assertTrue(error.message.orEmpty().endsWith(says), error.message)
            }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `a plan reply's calls may name the namespace or none`() =
        runTest {
            val accepted =
                listOf(
                    call("\"phoneagent\"", "\"phoneagent\"", "\"phoneagent\""),
                    call(),
                    call("null", "null", "null"),
                    call(null, "\"phoneagent\"", "null"),
                )
            for (reply in accepted) {
                server.enqueueSse(reply)
                val response = model(Kit.PLAN).send(Kit.request())
                assertEquals(listOf("get_weather"), response.toolCalls.map { it.name })
            }
        }

    @Test
    fun `a plan reply's call in another namespace fails wherever it shows up, before it is used`() =
        runTest {
            val refused =
                mapOf(
                    "added" to call(added = "\"other\""),
                    "done" to call(done = "\"other\""),
                    "final" to call(final = "\"other\""),
                    "another case" to call(done = "\"PhoneAgent\""),
                    "a number" to call(done = "1"),
                    "an object" to call(final = "{\"name\":\"phoneagent\"}"),
                    "a JSON reply" to
                        "{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"call_id\":\"c\"," +
                        "\"name\":\"get_weather\",\"namespace\":\"other\",\"arguments\":\"{}\"}]}",
                )
            for ((where, reply) in refused) {
                server.enqueueSse(reply)
                val deltas = Deltas()
                val error = assertThrows<ModelError.BadResponse>(where) { model(Kit.PLAN).send(Kit.request(), deltas) }
                assertEquals("bad response: a function_call is not in the request's namespace", error.message, where)
                if (where == "added") assertEquals(emptyList<Any>(), deltas.started, "the call was shown")
            }
            // An API key's replies are read as before.
            server.enqueueSse(call(added = "\"other\"", done = "\"other\"", final = "\"other\""))
            assertEquals(listOf("get_weather"), model(Kit.KEY).send(Kit.request()).toolCalls.map { it.name })
        }

    /**
     * A call whose done copy has [doneType] (the JSON after `"type":`, or no type) and names another
     * namespace, while the final copy is a `function_call` that names none: the merged call is checked.
     */
    private fun foreignInUntypedDone(doneType: String?): String {
        val type = doneType?.let { "\"type\":$it," }.orEmpty()
        val done =
            "{\"id\":\"fc_1\",$type\"status\":\"completed\",\"call_id\":\"call_1\",\"name\":\"get_weather\"," +
                "\"namespace\":\"other\",\"arguments\":\"{}\"}"
        val final =
            "{\"id\":\"fc_1\",\"type\":\"function_call\",\"status\":\"completed\",\"call_id\":\"call_1\"," +
                "\"name\":\"get_weather\",\"arguments\":\"{}\"}"
        return Kit.sse(
            "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":$done}",
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[$final]}}",
        )
    }

    @Test
    fun `a done copy without a type cannot carry another namespace into the merged call`() =
        runTest {
            server.enqueueSse(foreignInUntypedDone(null))
            val error = assertThrows<ModelError.BadResponse> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals("bad response: a function_call is not in the request's namespace", error.message)
        }

    @Test
    fun `a done copy whose type is null cannot carry another namespace into the merged call`() =
        runTest {
            server.enqueueSse(foreignInUntypedDone("null"))
            val error = assertThrows<ModelError.BadResponse> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals("bad response: a function_call is not in the request's namespace", error.message)
        }
}
