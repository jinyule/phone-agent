package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * [IdTokenVerifier]: each token differs from one that holds in one thing,
 * so each check is shown to refuse on its own, under the problem it names.
 */
class IdTokenVerifierTest {
    private val asked = mutableListOf<String>()
    private val verifier =
        IdTokenVerifier(ISSUER) { kid ->
            asked += kid
            val key = mapOf("key-1" to KEY.public, "key-2" to OTHER.public)[kid]
            when {
                key != null -> KeyLookup.Found(key)
                kid == UNAVAILABLE -> KeyLookup.Unavailable
                else -> KeyLookup.Missing
            }
        }
    private val exchange = IdTokenContext.Exchange(CLIENT, NONCE)
    private val refresh = IdTokenContext.Refresh(CLIENT, SUBJECT, NONCE, AUTH_TIME)

    private fun check(
        token: String,
        context: IdTokenContext = exchange,
        access: String = ACCESS,
    ): IdTokenCheck = runBlocking { verifier.verify(token, access, context, NOW) }

    private fun problem(
        token: String,
        context: IdTokenContext = exchange,
    ): IdTokenProblem? = (check(token, context) as? IdTokenCheck.Invalid)?.problem

    private fun valid(
        token: String,
        context: IdTokenContext = exchange,
    ): IdClaims = assertInstanceOf(IdTokenCheck.Valid::class.java, check(token, context)).claims

    /** Each case of [cases] whose token is not refused for [expected], by name. */
    private fun notRefused(
        expected: IdTokenProblem,
        cases: Map<String, String>,
        context: IdTokenContext = exchange,
    ): List<String> = cases.filter { (_, token) -> problem(token, context) != expected }.keys.toList()

    /** Like [notRefused], each case a change to the claims of a token that holds. */
    private fun claimsNotRefused(
        expected: IdTokenProblem,
        cases: Map<String, Map<String, String?>>,
        context: IdTokenContext = exchange,
    ): List<String> = notRefused(expected, cases.mapValues { (_, change) -> token(change) }, context)

    @Test
    fun `a token of the issuer, for this client, now, with the attempt's nonce, holds`() {
        val claims = valid(token())
        assertEquals(SUBJECT, claims.subject)
        assertEquals(NONCE, claims.nonce)
        assertEquals(AUTH_TIME, claims.authTime)
        assertEquals("someone@example.test", claims.email)
        assertTrue(claims.emailVerified)
        assertEquals(listOf("key-1"), asked, "the key is looked up by the token's kid")
        assertEquals("IdClaims(***)", claims.toString())
    }

    @Test
    fun `optional claims may be absent, and a one-element audience and a matching azp are taken`() {
        val bare =
            valid(
                token(
                    mapOf(
                        "auth_time" to null,
                        "email" to null,
                        "email_verified" to null,
                        "at_hash" to null,
                        "sid" to null,
                    ),
                ),
            )
        assertNull(bare.authTime)
        assertNull(bare.email)
        assertFalse(bare.emailVerified)
        assertFalse(valid(token(mapOf("email_verified" to "false"))).emailVerified)
        val held =
            mapOf(
                "no typ" to token(header = """{"alg":"RS256","kid":"key-1"}"""),
                "array aud" to token(mapOf("aud" to "[${q(CLIENT.value)}]")),
                "azp" to token(mapOf("azp" to q(CLIENT.value))),
                "nbf now+5" to token(mapOf("nbf" to "${NOW + SKEW_S}")),
                "nbf 0" to token(mapOf("nbf" to "0")),
                "exp now-4" to token(mapOf("exp" to "${NOW - SKEW_S + 1}", "iat" to "${NOW - 100}")),
                "exp 2^40" to token(mapOf("exp" to "${1L shl 40}")),
                "iat now+5" to token(mapOf("iat" to "${NOW + SKEW_S}")),
                "iat 0" to token(mapOf("iat" to "0")),
                "iat = exp" to token(mapOf("iat" to "$NOW", "exp" to "$NOW")),
                "sub 255" to token(mapOf("sub" to q("s".repeat(MAX_SUBJECT)))),
                "other auth_time on exchange" to token(mapOf("auth_time" to "${AUTH_TIME - 1}")),
                "other key" to token(header = """{"alg":"RS256","kid":"key-2"}""", key = OTHER),
            )
        assertEquals(
            emptyList<String>(),
            held
                .filter { (_, token) ->
                    check(token) !is IdTokenCheck.Valid
                }.keys
                .toList(),
        )
    }

    @Test
    fun `a token up to the length limit is read, a longer one is not`() {
        // Header and signature take about 400 characters; the payload's base64 is 4/3 of its bytes.
        val pad = (MAX_TOKEN_LENGTH - 400) * 3 / 4 - payload(mapOf("pad" to q(""))).length
        val exact =
            (0..3)
                .flatMap { blanks -> (0..12).map { blanks to it } }
                .map { (blanks, extra) ->
                    val header = """{"alg":"RS256","kid":"key-1"${" ".repeat(blanks)}}"""
                    val payload = payload(mapOf("pad" to q("x".repeat(pad + extra))))
                    KEY.sign(header, payload)
                }.first { it.length == MAX_TOKEN_LENGTH }
        assertInstanceOf(IdTokenCheck.Valid::class.java, check(exact))
        assertEquals(IdTokenProblem.FORM, problem(token(mapOf("pad" to q("x".repeat(MAX_TOKEN_LENGTH))))))
    }

    @Test
    fun `anything but three canonical base64url segments of strict JSON objects is FORM`() {
        val good = token()
        val (header, payload, signature) = good.split('.')
        val last = BASE64URL_ALPHABET.indexOf(signature.last())
        val cases =
            mapOf(
                "two segments" to "$header.$payload",
                "four segments" to "$good.$signature",
                "empty signature" to "$header.$payload.",
                "empty header" to ".$payload.$signature",
                "padding" to "$header=.$payload.$signature",
                "standard alphabet" to "+${header.drop(1)}.$payload.$signature",
                "a blank" to "$header .$payload.$signature",
                "spare bits set" to "$header.$payload.${signature.dropLast(1)}${BASE64URL_ALPHABET[last + 1]}",
                "a group and one character" to "A.$payload.$signature",
                "header not JSON" to "${b64("not json")}.$payload.$signature",
                "header an array" to "${b64("[]")}.$payload.$signature",
                "header with a BOM" to "${b64(Char(0xFEFF) + """{"alg":"RS256","kid":"key-1"}""")}.$payload.$signature",
                "header member twice" to
                    KEY.sign("""{"alg":"RS256","kid":"key-1","kid":"key-1"}""", payload(emptyMap())),
                "payload not JSON" to "$header.${b64("{")}.$signature",
                "payload claim twice" to KEY.sign(HEADER, payload(emptyMap()).replace("{", """{"sub":"other",""")),
                "payload nested twice" to KEY.sign(HEADER, payload(mapOf("o" to """{"a":1,"a":1}"""))),
            )
        assertEquals("$header.$payload.$signature", good)
        assertEquals(0, last % 4, "the last character of a 256-byte signature carries spare bits")
        assertEquals(emptyList<String>(), notRefused(IdTokenProblem.FORM, cases))
        assertEquals(emptyList<String>(), asked, "no key is looked up for a token of the wrong form")
    }

    @Test
    fun `a header other than RS256 with a kid, or naming a trust source or extension, is HEADER`() {
        val headers =
            mapOf(
                "RS512" to """{"alg":"RS512","kid":"key-1"}""",
                "lower case" to """{"alg":"rs256","kid":"key-1"}""",
                "HS256" to """{"alg":"HS256","kid":"key-1"}""",
                "none" to """{"alg":"none","kid":"key-1"}""",
                "no alg" to """{"kid":"key-1"}""",
                "alg array" to """{"alg":["RS256"],"kid":"key-1"}""",
                "no kid" to """{"alg":"RS256"}""",
                "empty kid" to """{"alg":"RS256","kid":""}""",
                "kid number" to """{"alg":"RS256","kid":1}""",
                "typ at+jwt" to """{"alg":"RS256","kid":"key-1","typ":"at+jwt"}""",
                "typ number" to """{"alg":"RS256","kid":"key-1","typ":1}""",
                "typ null" to """{"alg":"RS256","kid":"key-1","typ":null}""",
                "crit" to """{"alg":"RS256","kid":"key-1","crit":["exp"]}""",
                "jku" to """{"alg":"RS256","kid":"key-1","jku":"https://keys.example.test/jwks"}""",
                "jwk" to """{"alg":"RS256","kid":"key-1","jwk":${KEY.jwk()}}""",
                "x5u" to """{"alg":"RS256","kid":"key-1","x5u":"https://keys.example.test/cert"}""",
                "x5c" to """{"alg":"RS256","kid":"key-1","x5c":["AAAA"]}""",
                "b64" to """{"alg":"RS256","kid":"key-1","b64":false}""",
                "cty" to """{"alg":"RS256","kid":"key-1","cty":"JWT"}""",
                "zip" to """{"alg":"RS256","kid":"key-1","zip":"DEF"}""",
                "enc" to """{"alg":"RS256","kid":"key-1","enc":"A256GCM"}""",
            )
        assertEquals(
            emptyList<String>(),
            notRefused(
                IdTokenProblem.HEADER,
                headers.mapValues { (_, header) ->
                    token(header = header)
                },
            ),
        )
        assertEquals(emptyList<String>(), asked, "no key is looked up for a refused header")
    }

    @Test
    fun `a kid the keys fetched for it lack is KEY`() {
        assertEquals(IdTokenProblem.KEY, problem(token(header = """{"alg":"RS256","kid":"key-3"}""")))
        assertEquals(listOf("key-3"), asked)
    }

    @Test
    fun `a token whose keys cannot be had now is unchecked, neither held nor refused`() {
        assertEquals(IdTokenCheck.Unchecked, check(token(header = """{"alg":"RS256","kid":"$UNAVAILABLE"}""")))
        assertEquals(listOf(UNAVAILABLE), asked)
    }

    @Test
    fun `a signature that does not verify with the kid's key is SIGNATURE`() {
        val good = token()
        val (header, _, signature) = good.split('.')
        val other = payload(mapOf("sub" to q("someone-else")))
        val retyped = b64("""{"alg":"RS256","kid":"key-1"}""")
        val cases =
            mapOf(
                "signed by another key" to token(key = OTHER),
                "payload swapped" to "$header.${b64(other)}.$signature",
                "header swapped" to "$retyped.${good.split('.')[1]}.$signature",
                "short signature" to "$header.${good.split('.')[1]}.${signature.take(40)}",
                "a header nimbus cannot read" to token(header = """{"alg":"RS256","kid":"key-1","x5t":5}"""),
            )
        assertEquals(emptyList<String>(), notRefused(IdTokenProblem.SIGNATURE, cases))
    }

    @Test
    fun `a key the verifier cannot use is SIGNATURE, not a crash`() {
        val unusable =
            object : RSAPublicKey {
                override fun getModulus(): BigInteger = BigInteger.ONE

                override fun getPublicExponent(): BigInteger = BigInteger.valueOf(65_537)

                override fun getAlgorithm(): String = "RSA"

                override fun getFormat(): String? = null

                override fun getEncoded(): ByteArray? = null
            }
        val withUnusable = IdTokenVerifier(ISSUER) { KeyLookup.Found(unusable) }
        val result = runBlocking { withUnusable.verify(token(), ACCESS, exchange, NOW) }
        assertEquals(IdTokenProblem.SIGNATURE, (result as? IdTokenCheck.Invalid)?.problem)
    }

    @Test
    fun `an iss other than the issuer, exactly, is ISSUER`() {
        val cases =
            mapOf(
                "other" to mapOf("iss" to q("https://other.example.test")),
                "trailing slash" to mapOf("iss" to q("$ISSUER/")),
                "missing" to mapOf("iss" to null),
                "number" to mapOf("iss" to "1"),
                "array" to mapOf("iss" to "[${q(ISSUER)}]"),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.ISSUER, cases))
    }

    @Test
    fun `an aud other than this client alone, or another azp, is AUDIENCE`() {
        val cases =
            mapOf(
                "other" to mapOf("aud" to q("oaiapp_other")),
                "missing" to mapOf("aud" to null),
                "two" to mapOf("aud" to "[${q(CLIENT.value)},${q("oaiapp_other")}]"),
                "empty array" to mapOf("aud" to "[]"),
                "other in array" to mapOf("aud" to "[${q("oaiapp_other")}]"),
                "nested" to mapOf("aud" to "[[${q(CLIENT.value)}]]"),
                "number" to mapOf("aud" to "1"),
                "azp other" to mapOf("azp" to q("oaiapp_other")),
                "azp number" to mapOf("azp" to "1"),
                "azp null" to mapOf("azp" to "null"),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.AUDIENCE, cases))
    }

    @Test
    fun `times missing, malformed, or not fitting now are TIME`() {
        val cases =
            mapOf(
                "exp missing" to mapOf("exp" to null),
                "exp past" to mapOf("exp" to "${NOW - SKEW_S}", "iat" to "${NOW - 100}"),
                "exp string" to mapOf("exp" to q("${NOW + 3600}")),
                "exp fraction" to mapOf("exp" to "${NOW + 3600}.5"),
                "exp exponent" to mapOf("exp" to "2e9"),
                "exp past 2^40" to mapOf("exp" to "${(1L shl 40) + 1}"),
                "exp object" to mapOf("exp" to "{}"),
                "exp boolean" to mapOf("exp" to "true"),
                "iat missing" to mapOf("iat" to null),
                "iat future" to mapOf("iat" to "${NOW + SKEW_S + 1}"),
                "iat negative" to mapOf("iat" to "-1"),
                "iat after exp" to mapOf("iat" to "$NOW", "exp" to "${NOW - 1}"),
                "nbf future" to mapOf("nbf" to "${NOW + SKEW_S + 1}"),
                "nbf string" to mapOf("nbf" to q("0")),
                "nbf null" to mapOf("nbf" to "null"),
                "auth_time string" to mapOf("auth_time" to q("$AUTH_TIME")),
                "auth_time negative" to mapOf("auth_time" to "-1"),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.TIME, cases))
    }

    @Test
    fun `the time leeway is the limits', from none to five minutes`() {
        fun problem(
            skew: Duration,
            changes: Map<String, String?>,
        ): IdTokenProblem? {
            val limited = IdTokenVerifier(ISSUER, IdTokenLimits(skew)) { KeyLookup.Found(KEY.public) }
            val check = runBlocking { limited.verify(token(changes), ACCESS, exchange, NOW) }
            return (check as? IdTokenCheck.Invalid)?.problem
        }
        val most = MAX_SKEW.inWholeSeconds
        val cases =
            listOf(
                Triple(0.seconds, mapOf("iat" to "$NOW"), null),
                Triple(0.seconds, mapOf("iat" to "${NOW + 1}"), IdTokenProblem.TIME),
                Triple(0.seconds, mapOf("exp" to "${NOW + 1}"), null),
                Triple(0.seconds, mapOf("exp" to "$NOW", "iat" to "${NOW - 100}"), IdTokenProblem.TIME),
                Triple(0.seconds, mapOf("nbf" to "$NOW"), null),
                Triple(0.seconds, mapOf("nbf" to "${NOW + 1}"), IdTokenProblem.TIME),
                Triple(MAX_SKEW, mapOf("iat" to "${NOW + most}"), null),
                Triple(MAX_SKEW, mapOf("iat" to "${NOW + most + 1}"), IdTokenProblem.TIME),
                Triple(MAX_SKEW, mapOf("exp" to "${NOW - most + 1}", "iat" to "${NOW - 2 * most}"), null),
                Triple(MAX_SKEW, mapOf("exp" to "${NOW - most}", "iat" to "${NOW - 2 * most}"), IdTokenProblem.TIME),
                Triple(MAX_SKEW, mapOf("nbf" to "${NOW + most}"), null),
                Triple(MAX_SKEW, mapOf("nbf" to "${NOW + most + 1}"), IdTokenProblem.TIME),
            )
        val wrong = cases.filter { (skew, changes, expected) -> problem(skew, changes) != expected }
        assertEquals(emptyList<Triple<Duration, Map<String, String?>, IdTokenProblem?>>(), wrong)
    }

    @Test
    fun `the time leeway is whole seconds, from none to five minutes`() {
        assertEquals(5.seconds, IdTokenLimits().skew)
        assertEquals(5.minutes, MAX_SKEW)
        assertEquals(0.seconds, IdTokenLimits(0.seconds).skew)
        assertEquals(MAX_SKEW, IdTokenLimits(MAX_SKEW).skew)
        for (bad in listOf((-1).seconds, 1500.milliseconds, MAX_SKEW + 1.seconds, Duration.INFINITE)) {
            assertThrows<IllegalArgumentException>("$bad") { IdTokenLimits(bad) }
        }
    }

    @Test
    fun `a sub missing, empty, too long or another is SUBJECT`() {
        val cases =
            mapOf(
                "missing" to mapOf("sub" to null),
                "empty" to mapOf("sub" to q("")),
                "256" to mapOf("sub" to q("s".repeat(MAX_SUBJECT + 1))),
                "number" to mapOf("sub" to "1"),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.SUBJECT, cases))
        assertEquals(
            emptyList<String>(),
            claimsNotRefused(
                IdTokenProblem.SUBJECT,
                mapOf("other on refresh" to mapOf("sub" to q("user-test-2"))),
                refresh,
            ),
        )
        assertEquals(
            "user-test-2",
            valid(token(mapOf("sub" to q("user-test-2")))).subject,
            "an exchange takes any subject",
        )
    }

    @Test
    fun `an exchange needs the attempt's nonce`() {
        val cases =
            mapOf(
                "missing" to mapOf("nonce" to null),
                "other" to mapOf("nonce" to q("nonce-test-2")),
                "prefix" to mapOf("nonce" to q(NONCE.dropLast(1))),
                "number" to mapOf("nonce" to "1"),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.NONCE, cases))
    }

    @Test
    fun `a refresh's token is the registration's - same subject, and its nonce and auth_time when it has them`() {
        assertEquals(SUBJECT, valid(token(), refresh).subject)
        assertNull(valid(token(mapOf("nonce" to null)), refresh).nonce, "a refresh may bring no nonce")
        assertNull(valid(token(mapOf("auth_time" to null)), refresh).authTime)
        val unknownAuthTime = IdTokenContext.Refresh(CLIENT, SUBJECT, NONCE, null)
        assertEquals(AUTH_TIME - 1, valid(token(mapOf("auth_time" to "${AUTH_TIME - 1}")), unknownAuthTime).authTime)
        val nonces =
            mapOf(
                "other" to mapOf("nonce" to q("nonce-test-2")),
                "number" to mapOf("nonce" to "1"),
                "null" to mapOf("nonce" to "null"),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.NONCE, nonces, refresh))
        assertEquals(IdTokenProblem.TIME, problem(token(mapOf("auth_time" to "${AUTH_TIME + 1}")), refresh))
    }

    @Test
    fun `a sid or at_hash present but malformed or wrong is CLAIM`() {
        val cases =
            mapOf(
                "sid empty" to mapOf("sid" to q("")),
                "sid blank" to mapOf("sid" to q(" ")),
                "sid number" to mapOf("sid" to "1"),
                "sid null" to mapOf("sid" to "null"),
                "at_hash null" to mapOf("at_hash" to "null"),
                "at_hash of another token" to mapOf("at_hash" to q(expectedAtHash("test-access-2"))),
                "at_hash number" to mapOf("at_hash" to "1"),
                "at_hash full digest" to mapOf("at_hash" to q(b64(sha256(ACCESS)))),
            )
        assertEquals(emptyList<String>(), claimsNotRefused(IdTokenProblem.CLAIM, cases))
        assertEquals(IdTokenProblem.CLAIM, (check(token(), access = "test-access-2") as? IdTokenCheck.Invalid)?.problem)
    }

    @Test
    fun `an email is verified only when non-empty with email_verified the boolean true, and neither refuses`() {
        val emails =
            mapOf(
                "verified" to mapOf<String, String?>(),
                "unverified" to mapOf("email_verified" to "false"),
                "no email_verified" to mapOf("email_verified" to null),
                "email_verified string" to mapOf("email_verified" to q("true")),
                "email_verified number" to mapOf("email_verified" to "1"),
                "email_verified null" to mapOf("email_verified" to "null"),
                "empty email" to mapOf("email" to q("")),
                "email number" to mapOf("email" to "1"),
                "email null" to mapOf("email" to "null"),
                "no email" to mapOf("email" to null),
            )
        val seen = emails.mapValues { (_, change) -> valid(token(change)).let { it.email to it.emailVerified } }
        val address = "someone@example.test"
        assertEquals(
            mapOf(
                "verified" to (address to true),
                "unverified" to (address to false),
                "no email_verified" to (address to false),
                "email_verified string" to (address to false),
                "email_verified number" to (address to false),
                "email_verified null" to (address to false),
                "empty email" to (null to false),
                "email number" to (null to false),
                "email null" to (null to false),
                "no email" to (null to false),
            ),
            seen,
        )
    }

    @Test
    fun `at_hash is the left half of the access token's SHA-256`() {
        // OpenID Connect Core 1.0, appendix A.3.
        assertEquals("77QmUPtjPfzWtF2AnpK9RQ", atHashOf("jHkWEdUXMU1BwAsC4vtUsZwnNvTIxEl0z9K3vx5KF0Y"))
        assertEquals(expectedAtHash(ACCESS), atHashOf(ACCESS))
    }

    private companion object {
        const val NOW = 1_800_000_000L

        /** The default leeway of time checks, in seconds. */
        const val SKEW_S = 5L
        const val ISSUER = "https://auth.example.test"
        const val SUBJECT = "user-test-1"
        const val NONCE = "nonce-test-1"
        const val AUTH_TIME = NOW - 600
        const val ACCESS = "test-access-1"
        const val HEADER = """{"alg":"RS256","kid":"key-1","typ":"JWT"}"""

        /** The `kid` whose keys cannot be had. */
        const val UNAVAILABLE = "key-down"
        const val BASE64URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        val CLIENT = ClientId.parse("oaiapp_test-client")!!
        val KEY = TestKey("key-1")
        val OTHER = TestKey("key-2")

        fun q(text: String) = "\"$text\""

        fun sha256(text: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.US_ASCII))

        fun expectedAtHash(access: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(access).copyOf(16))

        val CLAIMS =
            linkedMapOf(
                "iss" to q(ISSUER),
                "aud" to q(CLIENT.value),
                "sub" to q(SUBJECT),
                "exp" to "${NOW + 3600}",
                "iat" to "${NOW - 10}",
                "nonce" to q(NONCE),
                "auth_time" to "$AUTH_TIME",
                "email" to q("someone@example.test"),
                "email_verified" to "true",
                "at_hash" to q(expectedAtHash(ACCESS)),
                "sid" to q("sid-test-1"),
            )

        /** The claims of a token that holds, with [changes]: a `null` value removes the claim. */
        fun payload(changes: Map<String, String?>): String {
            val all = LinkedHashMap<String, String>(CLAIMS)
            changes.forEach { (name, value) -> if (value == null) all.remove(name) else all[name] = value }
            return all.entries.joinToString(",", "{", "}") { (name, value) -> "${q(name)}:$value" }
        }

        fun token(
            changes: Map<String, String?> = emptyMap(),
            header: String = HEADER,
            key: TestKey = KEY,
        ): String = key.sign(header, payload(changes))
    }
}
