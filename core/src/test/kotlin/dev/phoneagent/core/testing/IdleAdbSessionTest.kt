package dev.phoneagent.core.testing

import dev.phoneagent.core.adb.AdbCommand
import dev.phoneagent.core.adb.CommandResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IdleAdbSessionTest {
    @Test
    fun itIsOpenWithItsBannerAndNoFeaturesUntilClosed() {
        val session = idleAdbSession("device::ro.product.name=probe")

        assertTrue(session.isOpen)
        assertEquals("device::ro.product.name=probe", session.banner)
        assertEquals(emptySet<String>(), session.features)
        session.close()
        assertFalse(session.isOpen)
    }

    @Test
    fun theDefaultBannerAnnouncesNoFeaturesAndOneWithFeaturesGivesThem() {
        assertEquals(emptySet<String>(), idleAdbSession().features)
        assertEquals(setOf("shell_v2", "cmd"), idleAdbSession("device::features=shell_v2,cmd").features)
    }

    @Test
    fun aCommandRunOnItFails() {
        val session = idleAdbSession()

        val result = runBlocking { withTimeout(TIMEOUT_MS) { session.run(AdbCommand("id")) } }

        assertInstanceOf(CommandResult.Failed::class.java, result)
    }
}

private const val TIMEOUT_MS = 10_000L
