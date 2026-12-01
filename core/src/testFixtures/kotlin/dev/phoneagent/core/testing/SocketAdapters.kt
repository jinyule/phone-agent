package dev.phoneagent.core.testing

import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.anthropic.AnthropicTimeouts
import dev.phoneagent.core.model.openai.HttpTimeouts
import dev.phoneagent.core.model.openai.OpenAiAdapters
import dev.phoneagent.core.ports.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.UUID
import javax.net.SocketFactory

/**
 * OpenAI adapters as the app makes them (default timeouts, I/O on [io]), except that their HTTP
 * client opens its sockets with [sockets]: for tests that watch which threads do socket I/O. Not for
 * tests of the adapters themselves, which build their clients in their own kits.
 */
fun openAiAdaptersOn(
    sockets: SocketFactory,
    credentials: CredentialResolver,
    io: CoroutineDispatcher = Dispatchers.IO,
): OpenAiAdapters =
    OpenAiAdapters(
        HttpTimeouts()
            .client()
            .newBuilder()
            .socketFactory(sockets)
            .build(),
        credentials,
        Clock.System,
        io,
        { "call_" + UUID.randomUUID().toString().replace("-", "") },
    )

/**
 * Anthropic adapters as the app makes them (default timeouts, I/O on [io]), except that their HTTP
 * client opens its sockets with [sockets], as [openAiAdaptersOn].
 */
fun anthropicAdaptersOn(
    sockets: SocketFactory,
    credentials: CredentialResolver,
    io: CoroutineDispatcher = Dispatchers.IO,
): AnthropicAdapters =
    AnthropicAdapters(
        AnthropicTimeouts()
            .client()
            .newBuilder()
            .socketFactory(sockets)
            .build(),
        credentials,
        Clock.System,
        io,
    )
