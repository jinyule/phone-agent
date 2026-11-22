@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [SignInPage]: which mode each attempt runs in, and how long an issued client is kept. */
class SignInPageTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val issued = checkNotNull(ClientId.parse("oaiapp_issued"))
    private val modes = mutableListOf<String>()
    private val results = ArrayDeque<Attempted>()
    private var gate: CompletableDeferred<Unit>? = null
    private val browser = BrowserOpener { true }
    private val callbackPage = CallbackPage("Sign-in", "Go back to PhoneAgent")

    private val attempts =
        SignInAttempts { attemptRef, mode, _, _ ->
            assertEquals(ref, attemptRef)
            modes +=
                when (mode) {
                    is SignInMode.New -> "new"
                    is SignInMode.Retry -> "retry ${mode.clientId}"
                    is SignInMode.Again -> "again ${mode.consent}"
                }
            gate?.await()
            results.removeFirst()
        }

    private fun failed(result: SignInResult = SignInResult.FAILED) = Attempted(result, issued)

    private fun SignInOutcome.shown() = Triple(result, unfinishedConnection, retriesLeft)

    @Test
    fun `an issued client is reused for three more attempts, then dropped`() =
        runTest {
            val page = SignInPage(attempts, ref, returning = false)
            results.addAll(List(4) { failed() })
            results += Attempted(SignInResult.TIMED_OUT)
            val shown = List(5) { page.signIn(browser, callbackPage).shown() }
            assertEquals(
                listOf(
                    Triple(SignInResult.FAILED, true, 3),
                    Triple(SignInResult.FAILED, true, 2),
                    Triple(SignInResult.FAILED, true, 1),
                    Triple(SignInResult.FAILED, true, 0),
                    Triple(SignInResult.TIMED_OUT, false, 0),
                ),
                shown,
            )
            assertEquals(listOf("new", "retry $issued", "retry $issued", "retry $issued", "new"), modes)
        }

    @Test
    fun `a retry that fails before the callback still counts, and one that signs in drops the client`() =
        runTest {
            val page = SignInPage(attempts, ref, returning = false)
            results += failed(SignInResult.NETWORK)
            results += Attempted(SignInResult.NO_BROWSER)
            results += Attempted(SignInResult.SIGNED_IN)
            results += Attempted(SignInResult.DENIED)
            val shown = List(4) { page.signIn(browser, callbackPage).shown() }
            assertEquals(
                listOf(
                    Triple(SignInResult.NETWORK, true, 3),
                    Triple(SignInResult.NO_BROWSER, true, 2),
                    Triple(SignInResult.SIGNED_IN, false, 0),
                    Triple(SignInResult.DENIED, false, 0),
                ),
                shown,
            )
            assertEquals(listOf("new", "retry $issued", "retry $issued", "new"), modes)
        }

    @Test
    fun `a plan-disabled sign-in is signed in too`() =
        runTest {
            val page = SignInPage(attempts, ref, returning = false)
            results += failed()
            results += Attempted(SignInResult.PLAN_DISABLED, issued)
            results += Attempted(SignInResult.SIGNED_IN)
            page.signIn(browser, callbackPage)
            assertEquals(Triple(SignInResult.PLAN_DISABLED, false, 0), page.signIn(browser, callbackPage).shown())
            page.signIn(browser, callbackPage)
            assertEquals(listOf("new", "retry $issued", "new"), modes)
            assertTrue(SignInResult.SIGNED_IN.signedIn && SignInResult.PLAN_DISABLED.signedIn)
            assertEquals(
                listOf(SignInResult.SIGNED_IN, SignInResult.PLAN_DISABLED),
                SignInResult.entries.filter { it.signedIn },
            )
        }

    @Test
    fun `signing in again always uses the registration's client, with consent only when asked`() =
        runTest {
            val page = SignInPage(attempts, ref, returning = true)
            results += failed()
            results += failed()
            assertEquals(
                Triple(SignInResult.FAILED, false, 0),
                page.signIn(browser, callbackPage, consent = true).shown(),
            )
            page.signIn(browser, callbackPage)
            assertEquals(listOf("again true", "again false"), modes)
        }

    @Test
    fun `one attempt at a time`() =
        runTest {
            val page = SignInPage(attempts, ref, returning = false)
            val gate = CompletableDeferred<Unit>().also { this@SignInPageTest.gate = it }
            results += failed()
            results += Attempted(SignInResult.SIGNED_IN)
            val first = async { page.signIn(browser, callbackPage) }
            val second = async { page.signIn(browser, callbackPage) }
            runCurrent()
            assertEquals(listOf("new"), modes, "the second waits for the first")
            gate.complete(Unit)
            assertEquals(
                listOf(SignInResult.FAILED, SignInResult.SIGNED_IN),
                listOf(first.await().result, second.await().result),
            )
            assertEquals(listOf("new", "retry $issued"), modes)
        }

    @Test
    fun `an outcome shows its result and counts`() {
        assertEquals(
            "SignInOutcome(FAILED, unfinishedConnection=true, retriesLeft=3)",
            SignInOutcome(SignInResult.FAILED, true, 3).toString(),
        )
    }
}
