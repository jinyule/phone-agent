package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.ContentReadStatus
import dev.phoneagent.eval.device.ContentWriteStdin
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.ok
import dev.phoneagent.eval.device.text
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Mode B's model on the phone, set once a batch through the debug model config: the gateway and
 * model of [LiveConfig], the model's window and whether it takes images ([LiveConfig.capabilities]:
 * a window nobody named would be pruned as a smaller one), its key, no retry of a failed request,
 * the saved settings reset first.
 * The request, key and all, goes on stdin only ([ContentWriteStdin]). Its status is then read until
 * the request, known by its nonce, ends: "test and save" really calls the model, so it spends up to
 * [TEST_AND_SAVE_REQUESTS] of the batch's requests. Anything but saved with no retry is a
 * [DeviceStateException]: the batch does not start.
 *
 * @param pause waits between two reads of the status.
 */
internal class PhoneModelConfig(
    private val adb: Adb,
    private val pause: () -> Unit = { Thread.sleep(POLL_MS) },
) {
    /** Sets [config] on the phone as the request [nonce] (`A-Z a-z 0-9 . _ : -`, 1 to 64). */
    fun configure(
        config: LiveConfig,
        nonce: String,
    ) {
        adb.ok(ContentWriteStdin(request(config, nonce)))
        for (look in 1..LOOKS) {
            val status = status(adb.text(ContentReadStatus))
            if (ended(status, nonce)) return
            if (look < LOOKS) pause()
        }
        refuse("the phone's test and save of the model did not end in time")
    }

    /** Whether [status] says the request [nonce] was saved with no retry; `false` while it runs. */
    private fun ended(
        status: JsonObject,
        nonce: String,
    ): Boolean {
        val state = status.string(STATE)
        val ours = status.string(NONCE) == nonce
        return when {
            state == RECEIVING || (state == RUNNING && ours) -> false
            state == BROKEN -> refuse("the phone could not read the model config${status.reason()}")
            !ours -> refuse("the phone's model config shows another request ($state)${status.reason()}")
            state != PASSED -> refuse("the phone's test and save of the model ended $state${status.reason()}")
            (status[RETRIES] as? JsonPrimitive)?.intOrNull != 0 -> refuse(NOT_ZERO)
            else -> true
        }
    }
}

/** The request for [config] as [nonce]: UTF-8 JSON with the key, for stdin only. */
private fun request(
    config: LiveConfig,
    nonce: String,
): ByteArray =
    buildJsonObject {
        put("baseUrl", config.baseUrl.toString())
        put("protocol", config.protocol.name)
        put("auth", "api_key")
        put("apiKey", config.key.reveal())
        putJsonObject("models") { put("main", config.model) }
        put("visionImages", config.capabilities.vision)
        put("contextTokens", config.capabilities.contextTokens)
        put("retries", 0)
        put("reset", true)
        put(NONCE, nonce)
    }.toString().toByteArray(Charsets.UTF_8)

/** The status as JSON; output that is not a JSON object is an [AdbException], which quotes none of it. */
private fun status(output: String): JsonObject =
    try {
        Json.parseToJsonElement(output).jsonObject
    } catch (ignoredQuoting: SerializationException) {
        // Its message quotes the output: keep only that it is not JSON.
        throw AdbException("content read of the model config status printed no JSON")
    } catch (ignoredShape: IllegalArgumentException) {
        // JSON, but not an object.
        throw AdbException("content read of the model config status printed no JSON object")
    }

private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The status's reason, such as `retries_unsaved` while the phone keeps tasks from starting, as
 * " (<reason>)"; empty without one, or for one that is not a lowercase word, which is not quoted.
 */
private fun JsonObject.reason(): String = string(REASON)?.takeIf(REASON_WORD::matches)?.let { " ($it)" }.orEmpty()

private fun refuse(problem: String): Nothing = throw DeviceStateException(problem)

/**
 * The most requests a "test and save" of one model sends, which the batch counts as spent: the
 * listing, the trial call and its retries without an option.
 */
internal const val TEST_AND_SAVE_REQUESTS: Int = 5

private const val STATE = "state"
private const val NONCE = "nonce"
private const val REASON = "reason"
private const val RETRIES = "retries"
private const val RECEIVING = "receiving"
private const val RUNNING = "running"
private const val BROKEN = "broken"
private const val PASSED = "passed"
private const val NOT_ZERO = "the phone saved the model with retries other than 0: its tasks would retry a rate limit"
private const val LOOKS = 240
private val REASON_WORD = Regex("[a-z_]{1,40}")
private const val POLL_MS = 500L
