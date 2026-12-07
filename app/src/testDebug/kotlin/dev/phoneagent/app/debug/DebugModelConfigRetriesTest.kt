package dev.phoneagent.app.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.core.agent.RetryInterceptor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/** A saved debug model configuration also sets how often the app's tasks retry a failed request. */
@RunWith(AndroidJUnit4::class)
class DebugModelConfigRetriesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()
    private val services by lazy {
        ModelServices(
            temp.newFolder("files"),
            temp.newFolder("no_backup"),
            SoftwareCipher(),
        )
    }
    private val retries by lazy { DebugRetries(File(temp.newFolder("debug"), "retries")) }
    private val config by lazy { DebugModelConfig(services, retries) }

    @After
    fun stop() {
        provider.close()
    }

    private fun request(extra: String = "") =
        """{"baseUrl":"${provider.baseUrl}","auth":"api_key","apiKey":"$KEY","models":{"main":"main-model"}$extra}"""

    private fun submit(text: String): JsonObject {
        runBlocking { config.submit(text.toByteArray())?.join() }
        val status = config.status()
        assertFalse(status, status.contains(KEY))
        return Json.parseToJsonElement(status).jsonObject
    }

    @Test
    fun aSavedRequestSavesItsRetriesForTheTasksAfterIt() {
        val none = submit(request(extra = ""","retries":0"""))
        assertEquals(listOf("passed", "0"), listOf(none.str("state"), none.str("retries")))
        assertEquals(0, retries.read()?.count)
        val default = submit(request())
        assertEquals(listOf("passed", "$PRODUCT"), listOf(default.str("state"), default.str("retries")))
        assertNull("no retries is the product's default", retries.read()?.count)
    }

    @Test
    fun aRequestThatIsNotSavedLeavesTheRetriesAsTheyWere() {
        assertEquals("passed", submit(request(extra = ""","retries":0""")).str("state"))
        provider.listingStatus = UNAUTHORIZED
        val failed = submit(request(extra = ""","retries":3"""))
        assertEquals("failed", failed.str("state"))
        assertNull(failed.str("retries"))
        assertEquals(0, retries.read()?.count)
    }

    @Test
    fun aResetDeletesTheRetriesWithTheSettings() {
        assertEquals("passed", submit(request(extra = ""","retries":0""")).str("state"))
        provider.listingStatus = UNAUTHORIZED
        assertEquals("failed", submit(request(extra = ""","reset":true,"retries":1""")).str("state"))
        assertNull(retries.read()?.count)
    }

    @Test
    fun retriesOtherThanAJsonDigitFromNoneToTheProductsAreBrokenRequests() {
        val counts = listOf("-1", "${PRODUCT + 1}", "\"0\"", "1e0", "0.0", "05", "true", "[0]", "{}", "2147483648")
        for (count in counts) {
            assertEquals(count, "broken", submit(request(extra = ""","retries":$count""")).str("state"))
        }
        assertNull(retries.read()?.count)
        assertEquals(emptyList<FakeProvider.Seen>(), provider.requests)
        assertEquals("passed", submit(request(extra = ""","retries":$PRODUCT""")).str("state"))
        assertEquals(PRODUCT, retries.read()?.count)
    }

    @Test
    fun anOutOfRangeRetryCountReportsOnlyWhereDecodingFailed() {
        val status = submit(request(extra = ""","retries":-1"""))
        assertEquals(
            mapOf("state" to "broken", "where" to "$"),
            status.mapValues { it.value.jsonPrimitive.content },
        )
        assertEquals(emptyList<FakeProvider.Seen>(), provider.requests)
    }

    @Test
    fun aNullCountIsTheProductsDefaultAsNoCountIs() {
        assertEquals("passed", submit(request(extra = ""","retries":0""")).str("state"))
        val none = submit(request(extra = ""","retries":null"""))
        assertEquals(listOf("passed", "$PRODUCT"), listOf(none.str("state"), none.str("retries")))
        assertNull(retries.read()?.count)
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"
        const val UNAUTHORIZED = 401
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
    }
}

private fun JsonObject.str(name: String) = get(name)?.jsonPrimitive?.content
