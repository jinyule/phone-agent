package dev.phoneagent.core.testing

import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.chatgpt.ChatGpt
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.model.chatgpt.ChatGptVault
import dev.phoneagent.core.model.chatgpt.HostIdStore
import dev.phoneagent.core.model.chatgpt.Limits
import dev.phoneagent.core.model.chatgpt.LoopbackLimits
import dev.phoneagent.core.model.chatgpt.SYSTEM_CLOCK
import dev.phoneagent.core.model.chatgpt.SignInLimits
import dev.phoneagent.core.model.chatgpt.assembled
import dev.phoneagent.core.model.chatgpt.atHashOf
import dev.phoneagent.core.model.openai.HttpTimeouts
import dev.phoneagent.core.model.openai.OpenAiAdapters
import dev.phoneagent.core.ports.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * ChatGPT sign-in as the app makes it ([ChatGpt.create]), but against [issuer], an origin such as
 * `http://127.0.0.1:8080` that a test serves, and with [attempt] as the time one sign-in may take.
 */
@Suppress("LongParameterList") // What ChatGpt.create takes, and the two things a test sets.
fun chatGptAt(
    issuer: String,
    vault: ChatGptVault,
    hostIds: HostIdStore,
    io: CoroutineDispatcher,
    scope: CoroutineScope,
    attempt: Duration = 10.minutes,
): ChatGpt {
    val limits = Limits(signIn = SignInLimits(LoopbackLimits(attempt)))
    return assembled(ChatGptEndpoints(issuer), vault, hostIds, io, scope, SYSTEM_CLOCK, limits = limits)
}

/** The `at_hash` an ID token issued with [accessToken] must have. */
fun idTokenAtHash(accessToken: String): String = atHashOf(accessToken)

/**
 * OpenAI adapters as the app makes them, except that every request, whatever host it names, is sent
 * to [server], an origin: a test can use the ChatGPT plan's fixed address without reaching OpenAI.
 */
fun openAiAdaptersTo(
    server: String,
    credentials: CredentialResolver,
    io: CoroutineDispatcher = Dispatchers.IO,
): OpenAiAdapters {
    val origin = server.toHttpUrl()
    return OpenAiAdapters(
        HttpTimeouts()
            .client()
            .newBuilder()
            .addInterceptor { chain ->
                val url =
                    chain
                        .request()
                        .url
                        .newBuilder()
                        .scheme(origin.scheme)
                        .host(origin.host)
                        .port(origin.port)
                        .build()
                chain.proceed(
                    chain
                        .request()
                        .newBuilder()
                        .url(url)
                        .build(),
                )
            }.build(),
        credentials,
        Clock.System,
        io,
        { "call_" + UUID.randomUUID().toString().replace("-", "") },
    )
}
