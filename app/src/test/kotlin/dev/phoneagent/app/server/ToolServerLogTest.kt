package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.ui.computer.ComputerViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog
import java.io.File

/** A marker no log line has unless the server's parts logged what a computer or the shell sent. */
private const val SENT = "sentbythecomputer"

/**
 * What the server's parts log while a computer is paired, makes calls and is refused, and while the
 * page makes a token: never a token, a digest, or what a computer or the shell sent.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerLogTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val hub = ToolServerHub(context, store, RecordingSlot())
    private val serving = Serving(hub)
    private val shell = ShellPairing(hub)
    private val port = freePort()

    @Before
    fun clear() {
        ShadowLog.clear()
    }

    @After
    fun stop() {
        serving.close()
    }

    /** Every line logged, tag, message and throwable included. */
    private fun logged(): String =
        ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString().orEmpty()}" }

    private fun assertNotLogged(
        what: String,
        text: String,
    ) {
        val lines = ShadowLog.getLogs().filter { "${it.msg} ${it.throwable?.stackTraceToString()}".contains(text) }
        assertEquals("$what logged", emptyList<String>(), lines.map { "${it.tag}: ${it.msg}" })
    }

    /** A legacy `tools/call` whose arguments are [SENT], answered as a whole. */
    private fun call(bearer: String): String {
        val body =
            """{"jsonrpc":"2.0","id":7,"method":"tools/call",""" +
                """"params":{"name":"phone_type","arguments":{"text":"$SENT-text","reason":"$SENT-reason"}}}"""
        val request =
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $bearer\r\n" +
                "Content-Type: application/json\r\nMCP-Protocol-Version: 2025-11-25\r\n" +
                "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
        return connect(port).use { socket ->
            socket.getOutputStream().write(request.toByteArray())
            val reader = socket.getInputStream().bufferedReader()
            generateSequence { reader.readLine() }.takeWhile { !it.startsWith("data:") }.joinToString("\n")
        }
    }

    @Test
    fun pairingCallsAndRefusalsLogNoTokenDigestOrWhatWasSent() {
        val digest = digestOf(TOKEN)
        store.save(ToolServerSettings(enabled = true, port = port))
        shell.answer(ShellPairing.SHELL_UID, ShellPairing.METHOD_PAIR, digest)
        shell.answer(ShellPairing.SHELL_UID, ShellPairing.METHOD_PAIR, "$SENT-$digest")
        shell.answer(ShellPairing.SHELL_UID, "$SENT-$digest", digest)
        assertThrows(SecurityException::class.java) { shell.answer(1000, "$SENT-$digest", digest) }
        shell.answer(ShellPairing.SHELL_UID, ShellPairing.METHOD_STATUS, "$SENT-arg")
        serving.start()
        awaitUntil("listening") { hub.state.value == ServerState.Listening(port, paused = false) }

        assertEquals(401, status(OTHER, port))
        assertTrue("answered", call(TOKEN).startsWith("HTTP/1.1 200"))
        awaitUntil("the refusal audited") {
            File(context.filesDir, "mcp/audit.jsonl")
                .takeIf { it.exists() }
                ?.readText()
                .orEmpty()
                .contains("busy")
        }

        assertNotLogged("the token", TOKEN)
        assertNotLogged("a wrong token", OTHER)
        assertNotLogged("the digest", digest)
        assertNotLogged("what was sent", SENT)
        // The lines are there: the pairing and the refusals are logged, by method and result.
        assertTrue(logged(), logged().contains("pair from the shell: ok"))
        assertTrue(logged(), logged().contains("refused an unknown method from uid 1000"))
    }

    @Test
    fun aTokenMadeOnThePhoneIsNotLogged() {
        val model = ComputerViewModel(hub) {}
        model.newToken()
        awaitUntil("the token shown") { model.page.value.token != null }
        val token = checkNotNull(model.page.value.token)
        assertNotLogged("the token", token)
        assertNotLogged("its digest", digestOf(token))
    }

    @Test
    fun aWriteThatFailsLogsOnlyItsClass() {
        listOf(context.filesDir, context.noBackupFilesDir).forEach { dir ->
            File(dir, "toolserver").deleteRecursively()
            File(dir, "toolserver").writeText("in the way")
        }
        shell.answer(ShellPairing.SHELL_UID, ShellPairing.METHOD_PAIR, digestOf(TOKEN))
        assertNotLogged("the digest", digestOf(TOKEN))
        assertNotLogged("the app's files", context.filesDir.path)
        assertNotLogged("the app's files", context.noBackupFilesDir.path)
        assertTrue(logged(), logged().contains("cannot write the server's files (java.io."))
    }
}
