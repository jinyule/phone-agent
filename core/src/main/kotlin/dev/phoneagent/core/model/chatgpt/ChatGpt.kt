package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import java.security.SecureRandom
import kotlin.time.TimeSource

/**
 * ChatGPT sign-in for the process: [sessions] hands out and ends sign-ins, the pages sign in. Build
 * one per process with [create]; everything it starts runs in the scope given there.
 */
public class ChatGpt internal constructor(
    /** The sign-ins: tokens, status, sign-out and deletion. */
    public val sessions: ChatGptSessions,
    private val flow: SignInFlow,
) {
    /** A page that registers a new sign-in under [ref], which must be free. */
    public fun newRegistration(ref: SecretRef): SignInPage = SignInPage(flow, ref, returning = false)

    /** A page that signs in again to the registration under [ref], with its client. */
    public fun signInAgain(ref: SecretRef): SignInPage = SignInPage(flow, ref, returning = true)

    /** Building the process's [ChatGpt]. */
    public companion object {
        /**
         * Sign-in against OpenAI, keeping records in [vault] and the host id in [hostIds]. Blocking
         * I/O runs on [io]; renewals, sign-outs and sign-in commits run in [scope], which should live
         * as long as the process.
         */
        public fun create(
            vault: ChatGptVault,
            hostIds: HostIdStore,
            io: CoroutineDispatcher,
            scope: CoroutineScope,
        ): ChatGpt = assembled(ChatGptEndpoints.OPENAI, vault, hostIds, io, scope, SYSTEM_CLOCK)
    }
}

/**
 * [ChatGpt] against [endpoints], on [clock] and [time]: what [ChatGpt.create] builds, and what
 * tests build with a local issuer.
 */
@Suppress("LongParameterList") // The production parts and the test seams, all named at the call site.
internal fun assembled(
    endpoints: ChatGptEndpoints,
    vault: ChatGptVault,
    hostIds: HostIdStore,
    io: CoroutineDispatcher,
    scope: CoroutineScope,
    clock: WallClock,
    time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    limits: Limits = Limits(),
): ChatGpt {
    val random = SecureRandom()
    val http = AuthHttp(io, limits.http)
    val tokens = TokenClient(endpoints, http)
    val idTokens =
        IdTokenVerifier(endpoints.issuer, limits.idTokens, JwksCache(http, endpoints.jwks, time, limits.jwks))
    val revocation = Discovery(http, endpoints, time)
    val sessions = ChatGptSessions(vault, tokens, idTokens, revocation, clock, time, scope, limits.sessions)
    val flow =
        SignInFlow(
            endpoints = endpoints,
            sessions = sessions,
            tokens = tokens,
            idTokens = idTokens,
            revoker = Revoker(tokens, revocation, time, limits.sessions),
            hostIds = HostIds(hostIds, random),
            random = random,
            clock = clock,
            time = time,
            listen = { SocketListener.bind(io) },
            scope = scope,
            limits = limits.signIn,
        )
    return ChatGpt(sessions, flow)
}

/** The device's wall clock, which [ChatGpt.create] uses. */
internal val SYSTEM_CLOCK: WallClock = WallClock(System::currentTimeMillis)

/** Every limit of sign-in, in one place for [assembled]. */
internal class Limits(
    val http: AuthLimits = AuthLimits(),
    val jwks: JwksLimits = JwksLimits(),
    val idTokens: IdTokenLimits = IdTokenLimits(),
    val sessions: SessionLimits = SessionLimits(),
    val signIn: SignInLimits = SignInLimits(),
)
