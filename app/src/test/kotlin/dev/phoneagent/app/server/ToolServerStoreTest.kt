package dev.phoneagent.app.server

import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.http.TokenDigest
import dev.phoneagent.core.protocol.http.ToolServerConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlin.io.encoding.Base64

/** The MCP server's settings and its token's digest on disk. */
class ToolServerStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val settingsFile get() = File(files, "toolserver/settings.json")
    private val digestFile get() = File(noBackup, "toolserver/token.sha256")

    private fun store() = ToolServerStore(files, noBackup)

    private fun sha256Hex(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    private val token = "test-token" + "A".repeat(TokenDigest.TOKEN_LENGTH - "test-token".length)
    private val digest = sha256Hex(token)

    @Test
    fun withNothingSavedTheServerIsOffOnItsDefaultPortAndUnpaired() {
        val store = store()
        assertEquals(ToolServerState.Loading, store.state.value)
        val loaded = store.load()
        assertEquals(ToolServerState.Loaded(ToolServerSettings(), Pairing.None), loaded)
        assertEquals(loaded, store.state.value)
        assertEquals(
            ToolServerSettings(enabled = false, port = 29470, confirm = Confirm.ON_PHONE, screenshots = true),
            loaded.settings,
        )
        assertFalse(settingsFile.exists() || digestFile.exists())
    }

    @Test
    fun anUpdateChangesTheSettingsAsReadFirst() {
        store().save(ToolServerSettings(enabled = true, port = 29471, screenshots = false))
        val store = store()
        store.update { it.copy(confirm = Confirm.REFUSE) }
        val expected = ToolServerSettings(enabled = true, port = 29471, confirm = Confirm.REFUSE, screenshots = false)
        assertEquals(expected, (store.state.value as ToolServerState.Loaded).settings)
        assertEquals(expected, store().load().settings)
    }

    @Test
    fun anUpdateOfSettingsThatCannotBeReadChangesTheDefaults() {
        settingsFile.parentFile!!.mkdirs()
        settingsFile.writeText("{ not json")
        val store = store()
        store.update { it.copy(enabled = true) }
        assertEquals(ToolServerSettings(enabled = true), store().load().settings)
    }

    @Test
    fun savedSettingsArePublishedAndLoadAgainFromTheirFile() {
        val settings = ToolServerSettings(enabled = true, port = 29471, confirm = Confirm.REFUSE, screenshots = false)
        val store = store()
        store.save(settings)
        assertEquals(ToolServerState.Loaded(settings, Pairing.None), store.state.value)
        assertTrue(settingsFile.isFile)
        assertEquals(settings, store().load().settings)
    }

    @Test
    fun settingsThatCannotBeUsedLoadAsNoneUntilSavedAgain() {
        val shapes: Map<String, (File) -> Unit> =
            mapOf(
                "not JSON" to { it.writeText("{ not json") },
                "a port out of range" to { it.writeText("""{"port":80}""") },
                "an unknown confirmation" to { it.writeText("""{"confirm":"MAYBE"}""") },
                "an unknown key" to { it.writeText("""{"bind":"0.0.0.0"}""") },
                "no read permission" to { SettingsFixtures.unreadable(it, """{"enabled":true}""") },
                "a directory in its place" to { SettingsFixtures.directoryAt(it) },
            )
        // Collected first, so each shape shows what it loads as.
        val loads =
            shapes.mapValues { (name, make) ->
                val dir = temp.newFolder(name)
                File(dir, "toolserver").mkdirs()
                make(File(dir, "toolserver/settings.json"))
                ToolServerStore(dir, noBackup).load().settings
            }
        assertEquals(shapes.mapValues { null }, loads)

        val dir = temp.newFolder("saved again")
        File(dir, "toolserver").mkdirs()
        File(dir, "toolserver/settings.json").writeText("{ not json")
        val store = ToolServerStore(dir, noBackup)
        assertEquals(null, store.load().settings)
        store.save(ToolServerSettings())
        assertEquals(ToolServerSettings(), ToolServerStore(dir, noBackup).load().settings)
    }

    @Test
    fun thePortIsOneTheServerTakes() {
        for (port in listOf(1023, 65_536, 0, -1)) {
            assertThrows("port $port", IllegalArgumentException::class.java) { ToolServerSettings(port = port) }
        }
        for (port in listOf(1024, 65_535)) {
            assertEquals(ToolServerConfig(port = port), ToolServerSettings(port = port).server())
        }
    }

    @Test
    fun aPortTypedOnThePageIsTakenOnlyWhenTheServerTakesIt() {
        for (text in listOf("1024", " 1024 ", "29470", "65535")) {
            assertEquals(text, text.trim().toInt(), serverPort(text))
        }
        for (text in listOf("1023", "65536", "0", "-1", "-29500", "", "port", "29500x", "2147483648")) {
            assertEquals(text, null, serverPort(text))
        }
    }

    @Test
    fun theComputersTasksGetScreenshotsAndConfirmationsAsSet() {
        assertEquals(ClientConfig(vision = true), ToolServerSettings(screenshots = true).client())
        assertEquals(ClientConfig(vision = false), ToolServerSettings(screenshots = false).client())
        assertFalse(ToolServerSettings(confirm = Confirm.ON_PHONE).unattended)
        assertTrue(ToolServerSettings(confirm = Confirm.REFUSE).unattended)
    }

    @Test
    fun pairingKeepsTheDigestOnlyAndChecksTokensByIt() {
        val store = store()
        store.pair(digest)
        assertEquals(digest, digestFile.readText())
        val pairing = (store.state.value as ToolServerState.Loaded).pairing as Pairing.Paired
        assertEquals(digest, pairing.digest)
        assertTrue(pairing.verifier().verify(token))
        assertFalse(
            pairing.verifier().verify("test-other" + "B".repeat(TokenDigest.TOKEN_LENGTH - "test-other".length)),
        )
        assertEquals(pairing.digest, (store().load().pairing as Pairing.Paired).digest)
    }

    @Test
    fun onlySixtyFourLowercaseHexDigitsPair() {
        val store = store()
        store.pair(digest)
        val before = store.state.value
        val refused =
            listOf(
                digest.dropLast(1),
                digest + "0",
                digest.uppercase(),
                digest.dropLast(1) + "g",
                digest.dropLast(1) + "\n",
                "",
            )
        for (bad in refused) {
            assertThrows(bad, IllegalArgumentException::class.java) { store.pair(bad) }
        }
        assertEquals(before, store.state.value)
        assertEquals(digest, digestFile.readText())
    }

    @Test
    fun pairingAgainWithTheSameDigestIsAChange() {
        val store = store()
        store.pair(digest)
        val first = store.state.value
        store.pair(digest)
        assertNotEquals(first, store.state.value)
    }

    @Test
    fun unpairingForgetsTheDigest() {
        val store = store()
        store.save(ToolServerSettings(enabled = true))
        store.pair(digest)
        store.unpair()
        assertEquals(ToolServerState.Loaded(ToolServerSettings(enabled = true), Pairing.None), store.state.value)
        assertFalse(digestFile.exists())
        assertEquals(Pairing.None, store().load().pairing)
        store.unpair()
        assertEquals(Pairing.None, (store.state.value as ToolServerState.Loaded).pairing)
    }

    @Test
    fun aDigestFileThatIsNotADigestIsBrokenUntilPairedAgain() {
        val shapes: Map<String, (File) -> Unit> =
            mapOf(
                "too short" to { it.writeText(digest.drop(1)) },
                "uppercase" to { it.writeText(digest.uppercase()) },
                "a line break after it" to { it.writeText(digest + "\n") },
                "no read permission" to { SettingsFixtures.unreadable(it, digest) },
                "a directory in its place" to { SettingsFixtures.directoryAt(it) },
            )
        val loads =
            shapes.mapValues { (name, make) ->
                val dir = temp.newFolder(name)
                File(dir, "toolserver").mkdirs()
                make(File(dir, "toolserver/token.sha256"))
                ToolServerStore(files, dir).load().pairing
            }
        assertEquals(shapes.mapValues { Pairing.Broken }, loads)

        digestFile.parentFile!!.mkdirs()
        digestFile.writeText("xyz")
        val store = store()
        assertEquals(Pairing.Broken, store.load().pairing)
        store.pair(digest)
        assertEquals(digest, (store.load().pairing as Pairing.Paired).digest)
    }

    @Test
    fun aNewTokenIsWellFormedAndOnlyItsDigestIsKept() {
        val store = store()
        val first = store.newToken()
        val second = store.newToken()
        assertNotEquals(first, second)
        for (made in listOf(first, second)) {
            assertTrue(made, TokenDigest.wellFormed(made))
        }
        assertEquals(sha256Hex(second), digestFile.readText())
        val pairing = (store.state.value as ToolServerState.Loaded).pairing as Pairing.Paired
        assertTrue(pairing.verifier().verify(second))
        assertFalse(pairing.verifier().verify(first))

        val raw = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(second)
        assertEquals(32, raw.size)
        val written =
            temp.root
                .walkTopDown()
                .filter { it.isFile }
                .toList()
        assertTrue(written.isNotEmpty())
        for (file in written) {
            val bytes = file.readBytes()
            assertFalse(file.path, String(bytes, Charsets.ISO_8859_1).contains(second))
            assertFalse(file.path, contains(bytes, raw))
        }
    }

    @Test
    fun aWriteThatFailsChangesNothing() {
        val store = store()
        store.save(ToolServerSettings(port = 29471))
        store.pair(digest)
        val before = store.state.value
        File(files, "toolserver").deleteRecursively()
        File(files, "toolserver").writeText("in the way")
        File(noBackup, "toolserver").deleteRecursively()
        File(noBackup, "toolserver").writeText("in the way")

        assertThrows(IOException::class.java) { store.save(ToolServerSettings(port = 29472)) }
        assertThrows(IOException::class.java) { store.pair(sha256Hex("other")) }
        assertThrows(IOException::class.java) { store.newToken() }
        assertEquals(before, store.state.value)
    }

    @Test
    fun aDigestThatCannotBeDeletedStaysPaired() {
        val store = store()
        store.pair(digest)
        val before = store.state.value
        val dir = digestFile.parentFile!!
        check(dir.setWritable(false, false)) { "write permission is not enforced here" }
        try {
            assertThrows(IOException::class.java) { store.unpair() }
        } finally {
            dir.setWritable(true, false)
        }
        assertEquals(before, store.state.value)
        assertArrayEquals(digest.toByteArray(), digestFile.readBytes())
    }

    private fun contains(
        haystack: ByteArray,
        needle: ByteArray,
    ): Boolean =
        (0..haystack.size - needle.size).any { start ->
            needle.indices.all { haystack[start + it] == needle[it] }
        }
}
