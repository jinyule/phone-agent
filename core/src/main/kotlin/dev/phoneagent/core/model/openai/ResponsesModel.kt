package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.ReasoningLevel
import dev.phoneagent.core.model.RequestSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * OpenAI Responses (model-layer §3.2): `POST {baseUrl}/responses`, stateless and streamed. Wire
 * mapping: [ResponsesWire]; stream assembly: [ResponsesStream].
 *
 * One `complete()` is one HTTP request, shaped by the request and its wire snapshot and nothing
 * else ([WireRules]; no mutable state). The one exception keeps the request as it is: with
 * [Credential.ChatGptPlan] the request goes to the plan route only ([PlanRoute]; another base URL
 * fails before the token is fetched), it is cut to the plan channel's constraints ([PlanMode]), a
 * 401 that classifies as a refused token ([PlanErrors.fromHttp]) gets one fresh token from
 * the resolver and a second request, whose failure is reported as it classifies (a second 401 as
 * [ModelError.Auth]), and the errors carry an [ErrorDiagnostic][dev.phoneagent.core.model.ErrorDiagnostic]
 * with the reply's request id ([RequestId]). Every
 * other failure goes to the caller (`requestError`); a 400 about `include` is
 * [ModelError.InvalidRequest] with the provider's `param`. Create instances with
 * [OpenAiAdapters.model].
 */
public class ResponsesModel internal constructor(
    private val profile: ProviderProfile,
    override val info: ModelInfo,
    options: WireOptions,
    private val blobs: BlobSource,
    private val env: AdapterEnv,
) : ChatModel {
    private val endpoint = "${profile.baseUrl}/responses".toHttpUrl()
    private val rules = WireRules.of(profile, info.capabilities, options)

    override fun prepare(reasoning: ReasoningLevel?): RequestSettings = rules.prepare(reasoning)

    override suspend fun complete(
        request: ChatRequest,
        onDelta: (Delta) -> Unit,
    ): ChatResponse {
        val sent = rules.accept(request)
        val plan = sent.plan
        // A plan's token goes to the plan route only; a profile naming another address fails here.
        val url = if (env.planRoute.checkedPlan(profile)) env.planRoute.responses else endpoint
        WireSupport.preflight(request)
        val images = if (sent.vision) ImageData.load(request, blobs) else ImageData.NONE
        val built = ResponsesWire(profile.id, info.model, sent.wire).body(request, images)
        val body = if (plan) PlanMode.enforce(built) else built
        var secret = env.secret(profile.credential, rejected = null)
        // Every secret sent so far: after a refresh the rejected token may still be echoed.
        var redactor = env.redactor(secret)
        var refreshed = false
        while (true) {
            val post = env.post(url, sent.headers, secret, body)
            val exchange = env.exchange(post, redactor) { read(it, plan, redactor, onDelta) }
            if (exchange is Exchange.Done) return exchange.value
            val failure = (exchange as Exchange.Failed).failure
            if (!plan) throw env.error(failure, plan = false, redactor)
            // Classified first: only a refused token is worth a fresh one, and only once.
            val classified = env.planError(failure, redactor)
            if (refreshed || !classified.renewsToken) throw classified.error
            refreshed = true
            secret = env.secret(profile.credential, rejected = secret)
            redactor = redactor.with(secret?.value)
        }
    }

    private suspend fun read(
        reply: HttpReply,
        plan: Boolean,
        redactor: Redactor,
        onDelta: (Delta) -> Unit,
    ): ChatResponse {
        val requestId = if (plan) RequestId.of(reply.headers, redactor) else null
        val stream = ResponsesStream(profile.id, info.model, plan, redactor, onDelta, requestId)
        return try {
            stream.readAll(reply)
        } catch (e: ModelError) {
            // Argument text shown before the failure may hold a secret only the whole text reveals.
            throw stream.failed(e)
        } catch (e: IllegalArgumentException) {
            // Provider values that break neutral-type invariants (ids, counts) are protocol violations,
            // named by the failure's class: its message is not quoted (model-layer §2).
            throw stream.failed(ModelError.BadResponse(INVARIANT, Unquoted.bare(e)))
        }
    }
}

/**
 * Reads the whole body of [reply] into this stream and returns its reply. A caller cancelled by the
 * time the body ended ends with the cancellation, also when the last read returned without
 * suspending, before the reply is judged.
 */
private suspend fun ResponsesStream.readAll(reply: HttpReply): ChatResponse {
    reply.readEvents(::accept, ::acceptJson)
    currentCoroutineContext().ensureActive()
    return finish()
}
