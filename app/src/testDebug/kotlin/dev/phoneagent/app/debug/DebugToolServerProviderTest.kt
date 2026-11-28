package dev.phoneagent.app.debug

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.declaredComponents
import dev.phoneagent.app.server.RecordingSlot
import dev.phoneagent.app.server.TOKEN
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerState
import dev.phoneagent.app.server.ToolServerStore
import dev.phoneagent.app.server.digestOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowLog

/** Who the debug build's server switches answer, what they log, and where they are declared. */
@RunWith(AndroidJUnit4::class)
class DebugToolServerProviderTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val hub = ToolServerHub(context, store, RecordingSlot())

    @Before
    fun install() {
        ToolServerHub.install(context, hub)
        Robolectric.setupContentProvider(DebugToolServerProvider::class.java, DEBUG_SERVER_AUTHORITY)
        ShadowBinder.setCallingUid(SHELL)
    }

    @After
    fun reset() {
        ShadowBinder.reset()
    }

    private fun call(
        method: String,
        arg: String? = null,
    ): Map<String, Any?> = context.callDebugServer(method, arg)

    @Test
    fun onlyTheShellIsAnswered() {
        for (uid in listOf(0, SYSTEM, APP)) {
            ShadowBinder.setCallingUid(uid)
            for (method in listOf("enable", "disable", "confirm", "settings")) {
                assertThrows("$method from $uid", SecurityException::class.java) { call(method, "refuse") }
            }
        }
        assertEquals("nothing was read or written", ToolServerState.Loading, store.state.value)
    }

    @Test
    fun anUnknownMethodIsNamedSo() {
        assertEquals(mapOf("result" to "unknown_method"), call("pair", digestOf(TOKEN)))
        assertEquals("nothing was read or written", ToolServerState.Loading, store.state.value)
    }

    @Test
    fun theLogNamesNeitherTheArgumentNorAnUnknownMethod() {
        ShadowLog.clear()
        call("confirm", "$SENT-arg")
        call("$SENT-method", "$SENT-arg")
        ShadowBinder.setCallingUid(APP)
        assertThrows(SecurityException::class.java) { call("$SENT-method") }
        val logged = ShadowLog.getLogs().map { "${it.tag}: ${it.msg}" }
        assertEquals(emptyList<String>(), logged.filter { SENT in it })
        assertTrue(logged.toString(), "PhoneAgentDebug: confirm from the shell: invalid_arg" in logged)
        assertTrue(logged.toString(), "PhoneAgentDebug: refused an unknown method from uid $APP" in logged)
    }

    @Test
    fun theDebugManifestDeclaresItForTheShellOnly() {
        assertTrue(DebugToolServerProvider::class.java.name in declaredComponents(context))

        @Suppress("DEPRECATION")
        val info = checkNotNull(context.packageManager.resolveContentProvider(DEBUG_SERVER_AUTHORITY, 0))
        assertEquals(DebugToolServerProvider::class.java.name, info.name)
        assertTrue(info.exported)
        assertEquals("android.permission.DUMP", info.readPermission)
        assertEquals("android.permission.DUMP", info.writePermission)
    }
}

private const val SHELL = 2000
private const val SYSTEM = 1000
private const val APP = 10_123

/** A marker no log line has unless the provider logged what the shell sent. */
private const val SENT = "sentbytheshell"
