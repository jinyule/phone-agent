package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.isDiagnosticIdentifier
import dev.phoneagent.core.model.isHttpStatus
import dev.phoneagent.core.text.ASCII_SPACES
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import java.util.Locale

/**
 * A provider's error report, from an HTTP error body or an error object inside a stream.
 *
 * @property message the provider's own words as an error shows them ([Redactor.quote]; truncated in [detail]).
 * @property code `error.code` (string or number), or `null`.
 * @property type `error.type`, or `null`.
 * @property param `error.param` as [Redactor.quote] shows it, or `null`.
 * @property body what the body held ([ErrorDiagnostic.body]); a stream's error says where it found one.
 */
internal data class ProviderError(
    val message: String,
    val code: String?,
    val type: String?,
    val param: String?,
    val body: BodyShape = BodyShape.ERROR_OBJECT,
) {
    /** [message] cut to a size that fits a log line and an error dialog. */
    val detail: String get() = message.take(DETAIL_LIMIT)

    companion object {
        private const val DETAIL_LIMIT = 500

        /** The bare literals that are JSON values besides numbers. */
        private val JSON_WORDS = setOf("true", "false", "null")

        /**
         * Parses an error body, read with the request's secrets masked in their exact forms
         * ([HttpReply.maskedText]). It is parsed before anything else is masked, so what the server
         * wrote is checked decoded ([of]); a body that is not JSON (a bare literal that is no JSON
         * value included, [holdsBareText]) becomes its own message as [Redactor.quote] shows it, with
         * no code and the shape [BodyShape.OTHER] whatever object holds the literal, and JSON that is not
         * an error object as [whole] shows it.
         */
        fun parse(
            body: String,
            redactor: Redactor,
        ): ProviderError {
            val clean = redactor.exact(body)
            val root =
                try {
                    Json.parseToJsonElement(clean)
                } catch (notJson: SerializationException) {
                    // HTML pages, plain-text proxies: the text itself is the best message we have.
                    val text = clean.trim().takeIf { it.isNotEmpty() }?.let(redactor::quote)
                    val shape = if (text == null) BodyShape.EMPTY else BodyShape.OTHER
                    return ProviderError(text ?: "(empty body: ${notJson::class.simpleName})", null, null, null, shape)
                }
            // Gemini's compatibility layer wraps the error object in an array.
            val obj = (if (root is JsonArray) root.firstOrNull() else root) as? JsonObject
            val bare = root.holdsBareText()
            val parsed =
                when {
                    bare -> ProviderError(redactor.quote(clean.trim()), null, null, null)
                    obj != null -> of(obj, redactor)
                    else -> ProviderError(whole(root, redactor), null, null, null)
                }
            // A bare literal makes the whole body text, whatever object holds it.
            return parsed.copy(body = if (bare) BodyShape.OTHER else shapeOf(root))
        }

        /** What a parsed body held: an error object, an admission `detail`, or something else. */
        private fun shapeOf(root: JsonElement): BodyShape =
            when {
                root !is JsonObject -> BodyShape.OTHER
                root["error"] is JsonObject -> BodyShape.ERROR_OBJECT
                "detail" in root -> BodyShape.DETAIL
                else -> BodyShape.OTHER
            }

        /**
         * Reads `{"error": {...}}`, `{"error": "text"}` and flat `{"message" | "detail" | "msg", "code"}`
         * bodies. The message, OpenRouter's `metadata.raw` and `param` are read decoded and shown as
         * [Redactor.quote] shows them; a body with no message field is its own message, as [whole]
         * shows it. Codes and types are only matched, kept whole or left out ([Redactor.verbatim]).
         */
        fun of(
            root: JsonObject,
            redactor: Redactor,
        ): ProviderError {
            val error = root["error"]
            val inner = error as? JsonObject ?: root
            val field =
                (error as? JsonPrimitive)?.contentOrNull
                    ?: inner.text("message")
                    ?: inner.text("detail")
                    ?: inner.text("title")
                    ?: inner.text("msg")
            // OpenRouter puts the upstream's words under metadata.raw; they explain "Provider returned error".
            val raw = (inner["metadata"] as? JsonObject)?.text("raw")
            val message =
                when {
                    field == null -> whole(root, redactor)
                    raw == null -> redactor.quote(field)
                    else -> "${redactor.quote(field)}: ${redactor.quote(raw)}"
                }
            return ProviderError(
                message = message,
                code = inner.scalar("code")?.let(redactor::verbatim),
                type = inner.text("type")?.let(redactor::verbatim),
                param = inner.text("param")?.let(redactor::quote),
            )
        }

        /**
         * All of [root], JSON the server wrote that has no message field to read: not shown at all
         * when [Redactor.quote] would not show a string in it (a name or a value, decoded), else
         * written back with each string masked while it is decoded text ([masked]), then masked
         * whole once more for what no string holds (a secret written as a number), by the exact
         * forms of the secrets only ([Redactor.exact]). Shapes are matched in each decoded string,
         * never on the whole written back: there an escape of a control character ends in a letter
         * (`\n`, `\t`), so a credential shape right after it would lose the word boundary it
         * starts with, and a quote of the JSON itself would pass for the quote of a token after
         * `Bearer`.
         */
        private fun whole(
            root: JsonElement,
            redactor: Redactor,
        ): String =
            if (root.strings().any { redactor.quote(it) == Redactor.WITHHELD }) {
                Redactor.WITHHELD
            } else {
                redactor.exact(root.masked(redactor).toString())
            }

        /**
         * This element with each string in it (member names and string values, at any depth) masked
         * as [Redactor.text] masks decoded text, a bare literal that is no JSON value ([isBareText])
         * as a string, written back quoted. Members whose names mask alike are kept as one, the later
         * value: it only shows less.
         */
        private fun JsonElement.masked(redactor: Redactor): JsonElement =
            when (this) {
                is JsonPrimitive -> if (isString || isBareText()) JsonPrimitive(redactor.text(content)) else this
                is JsonObject -> JsonObject(entries.associate { redactor.text(it.key) to it.value.masked(redactor) })
                is JsonArray -> JsonArray(map { it.masked(redactor) })
            }

        /** Whether this element holds a bare literal that is no JSON value ([isBareText]), at any depth. */
        private fun JsonElement.holdsBareText(): Boolean =
            when (this) {
                is JsonPrimitive -> isBareText()
                is JsonObject -> values.any { it.holdsBareText() }
                is JsonArray -> any { it.holdsBareText() }
            }

        /**
         * Whether this is a bare literal that is no JSON value. kotlinx reads text with no quotes,
         * ASCII white space or `{}[],:` as a literal, alone or as a value (`sk-…`, `Bearer<NBSP>…`,
         * `<p>…</p>`), and checks nothing in it: a body that holds one is not JSON, and a stream's
         * error event, which has no text of its own to quote, takes it for a string ([whole]). Only
         * `true`, `false`, `null` and numbers are values, a number as kotlinx's own serializer reads
         * a literal it writes back: one that toDoubleOrNull reads (toLongOrNull and toULongOrNull,
         * which it tries first, read a part of those). So `NaN`, `Infinity`, `1e400`, `1f` and `0x1p0`
         * are numbers too, written back as they are: none is a credential shape, and the request's
         * own secrets are masked in their exact forms ([Redactor.exact]) all the same.
         */
        private fun JsonPrimitive.isBareText(): Boolean =
            !isString && content !in JSON_WORDS && content.toDoubleOrNull() == null

        /** Every string in this element: member names, string values and [isBareText] literals, at any depth. */
        private fun JsonElement.strings(): Sequence<String> =
            when (this) {
                is JsonPrimitive -> if (isString || isBareText()) sequenceOf(content) else emptySequence()
                is JsonObject -> keys.asSequence() + values.asSequence().flatMap { it.strings() }
                is JsonArray -> asSequence().flatMap { it.strings() }
            }

        private fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

        private fun JsonObject.scalar(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    }
}

/**
 * Maps provider failures to [ModelError] (model-layer §2) for both OpenAI-style protocols. Order:
 * well-known codes (`error.code` / `error.type`) first, then the HTTP status, refined by phrases
 * from the message where providers share a status for different causes (403 = bad key, unpaid
 * bill or model not enabled). A 429 is only ever a rate limit or an exhausted quota. Codes and
 * phrases come from provider docs and the gateway fixtures under `core/src/test/resources/wire/`.
 *
 * ChatGPT plan sign-in (Sign in with ChatGPT, "Errors and recovery") reads no phrases at all: its
 * `detail` and messages are diagnostic text, not codes. A redirect first (not followed), then the
 * exact `error.code` alone ([PlanErrors.fromHttp]), then the status alone ([PlanErrors.status]); a wait
 * comes from the headers only; and every plan error carries an [ErrorDiagnostic]. A plan error
 * quotes none of the reply ([PlanErrors.shown]): not its words, not a redirect's target.
 */
internal object ProviderErrors {
    /**
     * The error for an HTTP failure of a request that is not a ChatGPT plan's (those go through
     * [PlanErrors.fromHttp], which also says whether a fresh token may help); [redactor] masks the
     * credentials the body may echo.
     */
    fun fromHttp(
        failure: HttpFailure,
        nowMs: Long,
        redactor: Redactor,
    ): ModelError {
        val error = ProviderError.parse(failure.body, redactor)
        return if (failure.status in Status.REDIRECTS) {
            redirect(failure, redactor)
        } else {
            val retryAfter = retryAfterMs(failure.headers, error.message, nowMs)
            byCode(error, retryAfter) ?: fromStatus(failure.status, error, retryAfter)
        }
    }

    /**
     * Redirects are not followed (one request per attempt): the same address fails again, so this
     * is a configuration error the user fixes, not something to retry.
     */
    private fun redirect(
        failure: HttpFailure,
        redactor: Redactor,
    ): ModelError {
        val target = failure.headers["Location"]?.let(redactor::quote)?.take(LOCATION_LIMIT) ?: "an unnamed address"
        return ModelError.InvalidRequest(
            param = null,
            detail = "HTTP ${failure.status} redirect to $target: check the base URL and use the final address",
        )
    }

    /**
     * The error for a failure reported inside a 200 stream (`error` chunk, `response.failed`), as
     * read with the stream's redactor ([ProviderError.of]). There is no HTTP status, so numeric
     * codes in the 4xx/5xx range stand in for one and unrecognized failures count as a server
     * error (500), which the caller may retry. A plan's ([plan]) reads no phrases, quotes none of
     * the reply ([PlanErrors.shown]) and carries an [ErrorDiagnostic] with no status and the
     * reply's [requestId].
     */
    fun fromStream(
        error: ProviderError,
        plan: Boolean,
        requestId: String? = null,
    ): ModelError {
        val status = error.code?.toIntOrNull()?.takeIf { it in Status.CLIENT_ERRORS || it in Status.SERVER_ERRORS }
        if (plan) {
            val shown = PlanErrors.shown(error)
            val mapped =
                planByCode(shown, null)?.error
                    ?: status?.let { PlanErrors.status(it, shown, null) }
                    ?: ModelError.Server(Status.INTERNAL_ERROR, shown.detail)
            return mapped.also { it.diagnostic = PlanErrors.diagnostic(null, error, requestId) }
        }
        val retryAfter = waitFromMessage(error.message)
        val overflow = Phrases.CONTEXT.any { it in error.message.lowercase(Locale.ROOT) }
        return byCode(error, retryAfter)
            ?: status?.let { fromStatus(it, error, retryAfter) }
            ?: if (overflow) {
                ModelError.ContextOverflow(error.detail)
            } else {
                ModelError.Server(Status.INTERNAL_ERROR, error.detail)
            }
    }

    /**
     * Server-requested delay: `retry-after-ms`, then `retry-after` (seconds or an HTTP date; a date
     * in the past means no wait), then "try again in 2s" phrases in the message (OpenAI, Azure and
     * Kimi state the wait only there). A source whose value is not a finite, non-negative wait that
     * fits in milliseconds (`Infinity`, `1e309`, `NaN`, `-5`) is skipped for the next one; large
     * valid waits pass through as they are (capping is the caller's policy).
     */
    fun retryAfterMs(
        headers: Headers,
        message: String,
        nowMs: Long,
    ): Long? = retryAfterHeaders(headers, nowMs) ?: waitFromMessage(message)

    /** [retryAfterMs] from the headers alone, the only wait a ChatGPT plan reads ([PlanErrors.fromHttp]). */
    fun retryAfterHeaders(
        headers: Headers,
        nowMs: Long,
    ): Long? =
        millis(headers["retry-after-ms"], 1.0)
            ?: millis(headers["retry-after"], MS_PER_SECOND)
            ?: headers.getDate("retry-after")?.let { (it.time - nowMs).coerceAtLeast(0) }

    private fun waitFromMessage(message: String): Long? =
        WAIT_PHRASE.find(message.lowercase(Locale.ROOT))?.let { match ->
            val unit = match.groupValues[2]
            millis(match.groupValues[1], if (unit.startsWith("ms") || unit.startsWith("milli")) 1.0 else MS_PER_SECOND)
        }

    /** [value] × [perUnit] in whole milliseconds; `null` unless it is a finite, non-negative wait within `Long`. */
    private fun millis(
        value: String?,
        perUnit: Double,
    ): Long? {
        val ms = (value?.trim()?.toDoubleOrNull() ?: return null) * perUnit
        return ms.takeIf { it.isFinite() && it >= 0 && it < Long.MAX_VALUE.toDouble() }?.toLong()
    }

    private fun byCode(
        error: ProviderError,
        retryAfter: Long?,
    ): ModelError? {
        val keys = listOfNotNull(error.code, error.type).map { it.lowercase(Locale.ROOT) }
        val rule = CODE_RULES.firstOrNull { rule -> keys.any(rule::matches) } ?: return null
        return rule.error(error, retryAfter, keys.first(rule::matches))
    }

    private fun fromStatus(
        status: Int,
        error: ProviderError,
        retryAfter: Long?,
    ): ModelError =
        when (status) {
            in Status.CLIENT_ERRORS -> clientError(status, error, retryAfter)
            Status.UNAVAILABLE, Status.OVERLOADED -> ModelError.Overloaded(retryAfter)
            in Status.SERVER_ERRORS -> ModelError.Server(status, error.detail)
            else -> ModelError.BadResponse("unexpected HTTP $status: ${error.detail}")
        }

    /** 4xx: the status decides where it is unambiguous, phrases where providers share one. */
    private fun clientError(
        status: Int,
        error: ProviderError,
        retryAfter: Long?,
    ): ModelError {
        val lower = error.message.lowercase(Locale.ROOT)

        fun says(phrases: List<String>) = phrases.any { it in lower }
        return when {
            status == Status.UNAUTHORIZED -> ModelError.Auth(error.detail)

            status == Status.PAYMENT_REQUIRED || says(Phrases.QUOTA) -> ModelError.QuotaExceeded(error.detail)

            // Before the context phrases: "too many tokens per minute" is a rate limit, not an overflow.
            status == Status.TOO_MANY_REQUESTS -> ModelError.RateLimited(retryAfter)

            status == Status.REQUEST_TIMEOUT -> ModelError.Network("HTTP 408: ${error.detail}")

            status == Status.CONFLICT -> ModelError.Server(status, error.detail)

            status == Status.TOO_LARGE || says(Phrases.CONTEXT) -> ModelError.ContextOverflow(error.detail)

            else -> rejected(status, error, ::says)
        }
    }

    /** Other 4xx: the request (tools, model, key) was refused. */
    private fun rejected(
        status: Int,
        error: ProviderError,
        says: (List<String>) -> Boolean,
    ): ModelError =
        when {
            says(Phrases.TOOLS) -> ModelError.InvalidRequest("tools", error.detail)
            says(Phrases.MODEL) || status == Status.NOT_FOUND -> ModelError.InvalidRequest("model", error.detail)
            status == Status.FORBIDDEN -> ModelError.Auth(error.detail)
            else -> ModelError.InvalidRequest(error.param, error.detail)
        }

    private const val MS_PER_SECOND = 1000.0
    private const val LOCATION_LIMIT = 300

    /**
     * "try again in 11.054s", "retry after 7 seconds", "try again after 20 seconds": ASCII spaces
     * and digits, and a unit that ends the word, on every platform.
     */
    private val WAIT_PHRASE =
        Regex(
            """(?:try again|retry)[$ASCII_SPACES]+(?:in|after)[$ASCII_SPACES]+([0-9]+(?:\.[0-9]+)?)""" +
                """[$ASCII_SPACES]*(ms|milliseconds?|s|secs?|seconds?)(?![A-Za-z0-9_])""",
        )
}

/** The ChatGPT plan's part of the mapping ([ProviderErrors]): status alone, token renewal, diagnostics. */
internal object PlanErrors {
    /** An index into `include` as OpenAI names it in `error.param` (`include[0]`), whole. */
    private val INCLUDE_INDEX = Regex("""include\[[0-9]{1,9}]""")

    /** What a plan error says in place of the reply's words. */
    const val WORDS_LEFT_OUT = "the reply's words are not kept for a ChatGPT plan; see the diagnostic"

    /**
     * A ChatGPT plan's HTTP failure: its error and whether one fresh token may help, both from the
     * same reading. A redirect comes first, whatever its body says. Then the exact `error.code`
     * ([planByCode]) when the status is one HTTP defines, then the status alone ([status]), which
     * makes any other status a [ModelError.BadResponse]; a wait comes from the headers only. One
     * fresh token is worth it for a 401 that classifies as [ModelError.Auth] (no code, an unknown
     * one, or a code for a refused token), unless the code it classified by says the grant itself
     * does not authorize the request, which a new token from the same grant cannot change.
     */
    fun fromHttp(
        failure: HttpFailure,
        nowMs: Long,
        redactor: Redactor,
    ): PlanFailure {
        val error = ProviderError.parse(failure.body, redactor)
        val wait = ProviderErrors.retryAfterHeaders(failure.headers, nowMs)
        val shown = shown(error)
        val redirect = failure.status in Status.REDIRECTS
        // Outside 100..599 the code is not looked up: the status fallback makes it a BadResponse.
        val matched = if (redirect || !isHttpStatus(failure.status)) null else planByCode(shown, wait)
        val mapped =
            when {
                redirect -> ModelError.InvalidRequest(null, "HTTP ${failure.status} redirect, not followed")
                matched != null -> matched.error
                else -> status(failure.status, shown, wait)
            }
        mapped.diagnostic = diagnostic(failure.status, error, RequestId.of(failure.headers, redactor))
        val renews = failure.status == Status.UNAUTHORIZED && mapped is ModelError.Auth && matched?.code !in Codes.GRANT
        return PlanFailure(mapped, renews)
    }

    /**
     * [error] as a plan error may show it: [WORDS_LEFT_OUT] for its words, which OpenAI treats as
     * diagnostic text and which may hold private text no mask recognizes, and its `param` only
     * when that is an identifier ([isDiagnosticIdentifier]) or an index into `include`, which
     * reads as `include` so "test and save" can still drop it ([WireNegotiation]). Of what it
     * keeps, the mapping by code reads the code alone (never the type), and the body shape goes
     * into the diagnostic only, which is made from [error] itself.
     */
    fun shown(error: ProviderError): ProviderError =
        error.copy(message = WORDS_LEFT_OUT, param = error.param?.let(::shownParam))

    private fun shownParam(param: String): String? =
        if (INCLUDE_INDEX.matches(param)) "include" else param.takeIf(::isDiagnosticIdentifier)

    /**
     * A plan failure without a code [ProviderErrors] knows: the status alone decides, never the
     * provider's words. The statuses the plan's docs name come first; the others keep what their
     * status alone means for other providers.
     */
    fun status(
        status: Int,
        error: ProviderError,
        wait: Long?,
    ): ModelError =
        when (status) {
            Status.BAD_REQUEST -> ModelError.InvalidRequest(error.param, error.detail)
            Status.UNAUTHORIZED -> ModelError.Auth(error.detail)
            Status.FORBIDDEN -> ModelError.PlanNotEligible(error.detail)
            Status.NOT_FOUND -> ModelError.InvalidRequest("model", error.detail)
            Status.TOO_MANY_REQUESTS -> ModelError.RateLimited(wait)
            Status.UNAVAILABLE, Status.OVERLOADED -> ModelError.Overloaded(wait)
            Status.PAYMENT_REQUIRED -> ModelError.QuotaExceeded(error.detail)
            Status.REQUEST_TIMEOUT -> ModelError.Network("HTTP 408: ${error.detail}")
            Status.CONFLICT -> ModelError.Server(status, error.detail)
            Status.TOO_LARGE -> ModelError.ContextOverflow(error.detail)
            in Status.CLIENT_ERRORS -> ModelError.InvalidRequest(error.param, error.detail)
            in Status.SERVER_ERRORS -> ModelError.Server(status, error.detail)
            else -> ModelError.BadResponse("unexpected HTTP $status: ${error.detail}")
        }

    /**
     * The diagnostic of a plan failure with [status] (`null` inside a stream). A status HTTP does
     * not define is left out: the failure still maps (as [ModelError.BadResponse]) and keeps its
     * code and request id.
     */
    fun diagnostic(
        status: Int?,
        error: ProviderError,
        requestId: String?,
    ) = ErrorDiagnostic(
        status?.takeIf(::isHttpStatus),
        error.body,
        error.code?.takeIf(::isDiagnosticIdentifier),
        requestId,
    )
}

/**
 * A ChatGPT plan's HTTP failure as [PlanErrors.fromHttp] reads it: the [error] to report and
 * whether one fresh token may help ([renewsToken]).
 */
internal class PlanFailure(
    val error: ModelError,
    val renewsToken: Boolean,
)

/** A plan code a [CodeRule] knows ([code], lowercase) and the [error] it made. */
private class PlanMatch(
    val error: ModelError,
    val code: String,
)

/**
 * A code rule: the keys it matches, exactly ([codes]) or by a prefix of other providers' code
 * families ([prefixes]), and the error it makes (the matched key is the refusal category).
 */
private class CodeRule(
    val codes: Set<String>,
    val prefixes: List<String> = emptyList(),
    val error: (ProviderError, Long?, String) -> ModelError,
) {
    fun matches(key: String): Boolean = key in codes || prefixes.any(key::startsWith)
}

/** First match wins, so the order is part of the mapping. */
private val CODE_RULES: List<CodeRule> =
    listOf(
        Codes.rule(Codes.CONTEXT) { e, _, _ -> ModelError.ContextOverflow(e.detail) },
        Codes.rule(Codes.QUOTA) { e, _, _ -> ModelError.QuotaExceeded(e.detail) },
        Codes.rule(Codes.PLAN) { e, _, _ -> ModelError.PlanNotEligible(e.detail) },
        Codes.rule(Codes.REFUSAL) { _, _, key -> ModelError.Refusal(key) },
        Codes.rule(Codes.OVERLOADED) { _, wait, _ -> ModelError.Overloaded(wait) },
        CodeRule(Codes.RATE_LIMIT, Codes.RATE_LIMIT_PREFIXES) { _, wait, _ -> ModelError.RateLimited(wait) },
        Codes.rule(Codes.SIGNED_OUT) { e, _, _ -> ModelError.Auth(e.detail) },
        Codes.rule(Codes.UNSUPPORTED) { e, _, _ -> ModelError.InvalidRequest(e.param ?: "request", e.detail) },
        Codes.rule(Codes.MODEL) { e, _, _ -> ModelError.InvalidRequest("model", e.detail) },
    )

/**
 * A plan's mapping by its exact `error.code` (lowercase), as the plan's docs say to classify:
 * never by its `type`, a code's prefix, or another provider's numeric code.
 */
private fun planByCode(
    error: ProviderError,
    wait: Long?,
): PlanMatch? {
    val code = error.code?.lowercase(Locale.ROOT)?.takeUnless { it.all(Char::isDigit) } ?: return null
    return CODE_RULES.firstOrNull { code in it.codes }?.let { PlanMatch(it.error(error, wait, code), code) }
}

/**
 * The `x-request-id` of a ChatGPT plan reply. OpenAI asks apps to keep it with plan errors
 * (Sign in with ChatGPT, "Errors and recovery") so the user can report them. It is kept only as an
 * identifier: 1 to 128 letters, digits and `._:-`, and only when masking leaves it as it is
 * ([Redactor.verbatim]); any other value is left out.
 */
internal object RequestId {
    private const val HEADER = "x-request-id"

    /** The request id in [headers], or `null` when there is none worth keeping. */
    fun of(
        headers: Headers,
        redactor: Redactor,
    ): String? =
        headers[HEADER]
            ?.trim()
            ?.takeIf(::isDiagnosticIdentifier)
            ?.let(redactor::verbatim)
}

/** HTTP statuses the mapping distinguishes. */
internal object Status {
    const val BAD_REQUEST = 400
    const val UNAUTHORIZED = 401
    const val PAYMENT_REQUIRED = 402
    const val FORBIDDEN = 403
    const val NOT_FOUND = 404
    const val REQUEST_TIMEOUT = 408
    const val CONFLICT = 409
    const val TOO_LARGE = 413
    const val UNPROCESSABLE = 422
    const val TOO_MANY_REQUESTS = 429
    const val INTERNAL_ERROR = 500
    const val UNAVAILABLE = 503
    const val OVERLOADED = 529
    val REDIRECTS = 300..399
    val CLIENT_ERRORS = 400..499
    val SERVER_ERRORS = 500..599
}

/** Error codes and types (lowercase). Provider-specific numeric codes are noted with their provider. */
private object Codes {
    fun rule(
        codes: Set<String>,
        error: (ProviderError, Long?, String) -> ModelError,
    ) = CodeRule(codes, error = error)

    val CONTEXT = setOf("context_length_exceeded", "context_window_exceeded")
    val QUOTA =
        setOf(
            "insufficient_quota",
            "credit_balance_exhausted",
            "organization_spend_limit_exceeded",
            "project_spend_limit_exceeded",
            "organization_usage_limit_exceeded",
            "usage_limit_reached",
            "subscription_sharing_usage_limit_exceeded",
            // Kimi; DashScope (Qwen); Volcengine Ark (Doubao); GLM "account in arrears"; SiliconFlow "balance".
            "exceeded_current_quota_error",
            "arrearage",
            "accountoverdueerror",
            "1113",
            "30001",
        )
    val PLAN = setOf("usage_not_included", "subscription_sharing_user_not_eligible")
    val REFUSAL =
        setOf(
            "content_filter",
            "content_policy_violation",
            "invalid_prompt",
            "cyber_policy",
            "bio_policy",
            "misalignment_policy_violation",
            // DashScope (Qwen) inspection; GLM "unsafe or sensitive content".
            "data_inspection_failed",
            "1301",
        )
    val OVERLOADED =
        setOf(
            "server_is_overloaded",
            "overloaded_error",
            "engine_overloaded_error",
            "subscription_sharing_usage_unavailable",
            "subscription_sharing_user_unavailable",
        )
    val RATE_LIMIT =
        setOf(
            "rate_limit_exceeded",
            "slow_down",
            "rate_limit_reached_error",
            "rate_limit_error",
            // GLM concurrency limit.
            "1302",
        )

    /** Ark `RateLimitExceeded.EndpointRPMExceeded`, DashScope `Throttling.RateQuota`. */
    val RATE_LIMIT_PREFIXES = listOf("ratelimitexceeded", "throttling")
    val SIGNED_OUT =
        setOf(
            "invalid_api_key",
            "subscription_sharing_invalid_user",
            "chatpass_v2_scope_not_authorized",
            "chatpass_v2_invalid_authorization_context",
        )

    /** The plan's codes for a grant that does not authorize the request ([PlanErrors.fromHttp]). */
    val GRANT = setOf("chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context")
    val UNSUPPORTED = setOf("subscription_sharing_unsupported_capability", "subscription_sharing_route_not_supported")
    val MODEL =
        setOf(
            "model_not_found",
            "modelnotopen",
            "model.notactivated",
            "model.accessdenied",
            // GLM "model does not exist" / "no permission"; SiliconFlow "model does not exist" / "not available".
            "1211",
            "1220",
            "20012",
            "30011",
        )
}

/** Lowercase phrases for statuses that providers share between causes. */
private object Phrases {
    val CONTEXT =
        listOf(
            "maximum context length",
            "context length",
            "context_length",
            "context window",
            "prompt is too long",
            "input is too long",
            "too many tokens",
            "token limit",
            "range of input length",
            "上下文长度",
            "超出最大长度",
            "超过最大长度",
        )
    val QUOTA =
        listOf(
            "insufficient balance",
            "balance is insufficient",
            "insufficient account balance",
            "requires more credits",
            "overdue balance",
            "欠费",
            "余额不足",
        )
    val TOOLS =
        listOf(
            "does not support tools",
            "does not support tool",
            "doesn't support tools",
            "tool use is not supported",
            "tool calling is not supported",
            "function calling is not supported",
            "does not support function calling",
            "support tool use",
            "tool choice requires",
            "不支持工具",
            "不支持函数调用",
        )
    val MODEL =
        listOf(
            "model_not_found",
            "model not found",
            "not found the model",
            "model does not exist",
            "no such model",
            "unknown model",
            "has not activated",
            "not activated",
            "not available for your account",
            "do not have access to the model",
            "does not have access to model",
            "模型不存在",
            "未开通",
            "无权访问",
        )
}
