package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.ContentReadStatus
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.device.sh
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Mode B's model on the phone: key on stdin only, no retry, read back by the request's nonce. */
class PhoneModelConfigTest {
    private val adb = FakeAdb()
    private var pauses = 0
    private val phone = PhoneModelConfig(adb) { pauses++ }
    private val config = LiveConfig.of(mapOf("PA_EVAL_API_KEY" to KEY), mapOf("eval.maxRequests" to "9"))

    @Test
    fun `the request carries the gateway, the model, the key and no retry on stdin, and nothing in its line`() {
        adb.answer(STATUS, status("passed", NONCE, retries = 0))
        phone.configure(config, NONCE)
        val request = Json.parseToJsonElement(adb.stdins.single().toString(Charsets.UTF_8)).jsonObject
        assertEquals(
            Json.parseToJsonElement(
                """{"baseUrl":"http://127.0.0.1:3425/v1","protocol":"OPENAI_CHAT_COMPLETIONS","auth":"api_key",""" +
                    """"apiKey":"$KEY","models":{"main":"gpt-6-luna"},"visionImages":false,""" +
                    """"contextTokens":128000,"retries":0,"reset":true,"nonce":"$NONCE"}""",
            ),
            request,
        )
        assertEquals(
            listOf(sh("content", "write", "--uri", "content://dev.phoneagent.debug.model/config"), STATUS),
            adb.lines,
        )
        assertFalse(adb.lines.any { KEY in it })
    }

    @Test
    fun `the request names the window and the images of the batch's model, as mode A's model has them`() {
        adb.answer(STATUS, status("passed", NONCE, retries = 0))
        val props = mapOf("eval.maxRequests" to "9", "eval.contextTokens" to "64000", "eval.vision" to "true")
        phone.configure(LiveConfig.of(mapOf("PA_EVAL_API_KEY" to KEY), props), NONCE)
        val request = Json.parseToJsonElement(adb.stdins.single().toString(Charsets.UTF_8)).jsonObject
        assertEquals(listOf("64000", "true"), listOf("contextTokens", "visionImages").map { "${request[it]}" })
    }

    @Test
    fun `the status is read until the request ends, past receiving and its own running`() {
        adb.answer(
            STATUS,
            out(status("receiving")),
            out(status("running", NONCE)),
            out(status("running", NONCE, model = "gpt-6-luna")),
            out(status("passed", NONCE, retries = 0)),
        )
        phone.configure(config, NONCE)
        assertEquals(3, pauses)
    }

    @Test
    fun `anything but saved with no retry, for this request, keeps the batch from starting`() {
        val cases =
            listOf(
                status("passed", NONCE, retries = 5) to "retries other than 0",
                status("passed", NONCE) to "retries other than 0",
                status("failed", NONCE) to "ended failed",
                status("invalid", NONCE) to "ended invalid",
                status("settings_broken", NONCE) to "ended settings_broken",
                status("busy", NONCE) to "ended busy",
                status("error", NONCE, reason = "retries_unsaved") to "ended error (retries_unsaved)",
                status("error", reason = "retries_unsaved") to "another request (error) (retries_unsaved)",
                status("broken", reason = "too_large") to "could not read the model config (too_large)",
                status("passed", "eval-other", retries = 0) to "another request (passed)",
                status("running", "eval-other") to "another request (running)",
                status("idle") to "another request (idle)",
            )
        for ((output, problem) in cases) {
            val fake = FakeAdb()
            fake.answer(STATUS, output)
            val failure =
                assertThrows<DeviceStateException>(problem) { PhoneModelConfig(fake) {}.configure(config, NONCE) }
            assertTrue(problem in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun `a request that never ends, a status not JSON, or a reason not a word fails without quoting it`() {
        adb.answer(STATUS, status("running", NONCE))
        val late = assertThrows<DeviceStateException> { phone.configure(config, NONCE) }
        assertEquals("the phone's test and save of the model did not end in time", late.message)
        assertEquals(LOOKS - 1, pauses)
        for (output in listOf("Error: $KEY not found\n", "[\"$KEY\"]\n")) {
            val fake = FakeAdb()
            fake.answer(STATUS, output)
            val failure = assertThrows<AdbException>(output) { PhoneModelConfig(fake) {}.configure(config, NONCE) }
            assertFalse(KEY in failure.message.orEmpty(), failure.message)
        }
        for (reason in listOf(KEY, "retries unsaved", "Retries_unsaved", "x".repeat(41))) {
            val fake = FakeAdb()
            fake.answer(STATUS, status("failed", NONCE, reason = reason))
            val failure = assertThrows<DeviceStateException> { PhoneModelConfig(fake) {}.configure(config, NONCE) }
            assertEquals("the phone's test and save of the model ended failed", failure.message)
        }
    }

    private companion object {
        const val KEY = "test-key-not-real"
        const val NONCE = "eval-20261122-1"
        const val LOOKS = 240
        val STATUS = line(ContentReadStatus)

        fun status(
            state: String,
            nonce: String? = null,
            retries: Int? = null,
            model: String? = null,
            reason: String? = null,
        ): String {
            val fields =
                buildMap {
                    put("state", JsonPrimitive(state))
                    nonce?.let { put("nonce", JsonPrimitive(it)) }
                    retries?.let { put("retries", JsonPrimitive(it)) }
                    model?.let { put("model", JsonPrimitive(it)) }
                    reason?.let { put("reason", JsonPrimitive(it)) }
                }
            return JsonObject(fields).toString() + "\n"
        }
    }
}
