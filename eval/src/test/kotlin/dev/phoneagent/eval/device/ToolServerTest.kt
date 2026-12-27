package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The phone's tool server as a batch drives it: started, paired, told how to confirm, stopped. */
class ToolServerTest {
    private val adb = FakeAdb()
    private var pauses = 0
    private val server = ToolServer(adb) { pauses++ }

    @Test
    fun `the status is read by its keys, and only the state while the settings cannot be read`() {
        val broken = bundle("state=settings_broken", "paired=true")
        adb.answer(STATUS, out(status("listening", serving = true)), out(broken))
        assertEquals(ToolServerStatusReport(ServerState.LISTENING, true, true, PORT, true), server.status())
        assertEquals(ToolServerStatusReport(ServerState.SETTINGS_BROKEN, false, false, null, false), server.status())
    }

    @Test
    fun `a status without a known state, a port or a flag fails`() {
        val broken =
            listOf(
                bundle("state=sleeping", "enabled=true", "paired=true", "port=$PORT", "serving=true"),
                bundle("state=listening", "enabled=true", "paired=true", "serving=true"),
                bundle("state=listening", "enabled=true", "paired=true", "port=0", "serving=true"),
                bundle("state=listening", "enabled=true", "paired=true", "port=$PORT", "serving=yes"),
                bundle("state=listening", "paired=true", "port=$PORT", "serving=true"),
                "Error: no provider\n",
            )
        for (output in broken) {
            val fake = FakeAdb()
            fake.answer(STATUS, output)
            assertThrows<AdbException>(output) { ToolServer(fake) {}.status() }
        }
    }

    @Test
    fun `starting enables, opens the page the server needs, pairs, and waits until it listens`() {
        adb.answer(ENABLE, bundle("result=ok", "needs_ui=true"))
        adb.answer(PAIR, bundle("result=ok"))
        adb.answer(
            STATUS,
            out(status("starting")),
            out(status("unpaired")),
            out(status("listening")),
            out(status("listening", serving = true)),
        )
        assertEquals(PORT, server.start(DIGEST))
        assertEquals(listOf(ENABLE, line(StartComputerPage), PAIR, STATUS, STATUS, STATUS, STATUS), adb.lines)
        assertEquals(3, pauses)
    }

    @Test
    fun `a server that serves already is not given its page`() {
        adb.answer(ENABLE, bundle("result=ok"))
        adb.answer(PAIR, bundle("result=ok"))
        adb.answer(STATUS, status("listening", serving = true))
        assertEquals(PORT, server.start(DIGEST))
        assertEquals(listOf(ENABLE, PAIR, STATUS), adb.lines)
    }

    @Test
    fun `a step answered with anything but ok, a taken port, broken settings or no listening stop the start`() {
        val cases =
            listOf(
                Triple(bundle("result=storage"), bundle("result=ok"), status("listening", serving = true)) to
                    "the tool server's enable answered storage",
                Triple(bundle("result=ok"), bundle("result=invalid_digest"), status("listening", serving = true)) to
                    "the tool server's pair answered invalid_digest",
                Triple(bundle("result=ok"), bundle("result=ok"), status("port_taken")) to
                    "another app holds the tool server's port $PORT",
                Triple(bundle("result=ok"), bundle("result=ok"), bundle("state=settings_broken", "paired=false")) to
                    "the app cannot read the tool server's settings",
                Triple(bundle("result=ok"), bundle("result=ok"), status("listening", paired = false, serving = true)) to
                    "the tool server did not listen in time; its state was listening",
            )
        for ((outputs, problem) in cases) {
            val fake = FakeAdb()
            fake.answer(ENABLE, outputs.first)
            fake.answer(PAIR, outputs.second)
            fake.answer(STATUS, outputs.third)
            val failure = assertThrows<DeviceStateException>(problem) { ToolServer(fake) {}.start(DIGEST) }
            assertEquals(problem, failure.message)
        }
        val silent = FakeAdb()
        silent.answer(ENABLE, bundle("needs_ui=false"))
        assertThrows<AdbException> { ToolServer(silent) {}.start(DIGEST) }
    }

    @Test
    fun `a server the user paused on the phone stops the start at once, telling to allow it again there`() {
        adb.answer(ENABLE, bundle("result=ok"))
        adb.answer(PAIR, bundle("result=ok"))
        adb.answer(STATUS, status("paused", serving = true))
        val failure = assertThrows<DeviceStateException> { server.start(DIGEST) }
        assertEquals(PAUSED, failure.message)
        assertEquals(listOf(ENABLE, PAIR, STATUS), adb.lines)
        assertEquals(0, pauses)
    }

    @Test
    fun `waiting for the server to listen gives up after its looks`() {
        adb.answer(ENABLE, bundle("result=ok"))
        adb.answer(PAIR, bundle("result=ok"))
        adb.answer(STATUS, status("starting"))
        assertThrows<DeviceStateException> { server.start(DIGEST) }
        assertEquals(LOOKS, adb.lines.count { it == STATUS })
        assertEquals(LOOKS - 1, pauses)
    }

    @Test
    fun `the confirmation is set as the mode names it, and a refused one fails`() {
        adb.answer(line(DebugToolServerConfirm(ConfirmMode.WAIT)), bundle("result=ok"))
        adb.answer(line(DebugToolServerConfirm(ConfirmMode.REFUSE)), bundle("result=invalid_arg"))
        server.confirm(ConfirmMode.WAIT)
        assertThrows<DeviceStateException> { server.confirm(ConfirmMode.REFUSE) }
    }

    @Test
    fun `stopping unpairs and turns the server off, reporting a step that fails and running the other`() {
        adb.answer(UNPAIR, bundle("result=ok"))
        adb.answer(DISABLE, bundle("result=ok"))
        assertEquals(emptyList<String>(), server.stop())
        assertEquals(listOf(UNPAIR, DISABLE), adb.lines)
        val failing = FakeAdb()
        failing.answer(UNPAIR, bundle("result=storage"))
        failing.answer(DISABLE, "Error\n")
        val problems = ToolServer(failing) {}.stop()
        assertEquals(2, problems.size)
        assertTrue(problems[0].startsWith("unpairing the tool server: the tool server's unpair answered storage"))
        assertTrue(problems[1].startsWith("turning the tool server off: "))
        assertEquals(listOf(UNPAIR, DISABLE), failing.lines)
    }

    private companion object {
        const val PORT = 27_311
        const val LOOKS = 40
        const val PAUSED =
            "the tool server on the phone is paused: tap \"Allow again\" on the phone, then run the batch again"
        val DIGEST = "ab".repeat(32)
        val STATUS = line(ToolServerStatus)
        val ENABLE = line(DebugToolServerEnable)
        val DISABLE = line(DebugToolServerDisable)
        val PAIR = line(ToolServerPair(DIGEST))
        val UNPAIR = line(ToolServerUnpair)

        fun bundle(vararg values: String) = "Result: Bundle[{${values.joinToString(", ")}}]\n"

        fun status(
            state: String,
            paired: Boolean = true,
            serving: Boolean = false,
        ) = bundle("state=$state", "enabled=true", "paired=$paired", "port=$PORT", "serving=$serving")
    }
}
