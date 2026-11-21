package dev.phoneagent.core.protocol.http

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

class ToolServerConfigTest {
    @Test
    fun `the defaults are the design's`() {
        val config = ToolServerConfig()
        assertEquals(29470, config.port)
        assertEquals(256 * 1024, config.maxBodyBytes)
        assertEquals(6, config.maxConnections, "the default queue of 4, plus 2")
        assertEquals(6, config.maxTurnedAway)
        assertEquals(2 * 6 + 6 + 1, config.threads, "a read and a write per served one, one per turned away, accept")
        assertEquals(10.seconds, config.headerDeadline)
        assertEquals(10.seconds, config.bodyDeadline)
        assertEquals(30.seconds, config.keepAlive)
        assertEquals(15.seconds, config.streamInterval)
        assertEquals(10.seconds, config.writeDeadline)
    }

    @Test
    fun `the default port is outside every range something else picks ports from`() {
        val port = ToolServerConfig.DEFAULT_PORT
        assertTrue(port < 32_768, "Linux and Android ephemeral ports, adbd's wireless debugging among them")
        assertTrue(port < 49_152, "macOS and Windows ephemeral ports, where `adb forward` binds on the computer")
        assertTrue(port < 30_000, "the app's fallback scan for the wireless debugging port (30000-65535)")
        assertTrue(port in 29_170..29_998, "a block IANA has left unassigned")
        for (taken in listOf(5037, 27_042) + (5554..5585)) assertFalse(port == taken, "$taken")
    }

    @Test
    fun `every bound is accepted, one past it is refused at construction`() {
        val accepted =
            listOf(
                ToolServerConfig(port = 1024),
                ToolServerConfig(port = 65_535),
                ToolServerConfig(maxBodyBytes = 4096),
                ToolServerConfig(maxBodyBytes = 4 * 1024 * 1024),
                ToolServerConfig(maxConnections = 1),
                ToolServerConfig(maxConnections = 16),
                ToolServerConfig(maxTurnedAway = 1),
                ToolServerConfig(maxTurnedAway = 16),
                ToolServerConfig(headerDeadlineMs = 1_000, bodyDeadlineMs = 1_000, writeDeadlineMs = 1_000),
                ToolServerConfig(headerDeadlineMs = 60_000, bodyDeadlineMs = 60_000, writeDeadlineMs = 60_000),
                ToolServerConfig(keepAliveMs = 1_000, streamIntervalMs = 5_000),
                ToolServerConfig(keepAliveMs = 300_000, streamIntervalMs = 60_000),
            )
        assertEquals(12, accepted.size)
        val refused =
            listOf(
                { ToolServerConfig(port = 1023) } to "port",
                { ToolServerConfig(port = 65_536) } to "port",
                { ToolServerConfig(maxBodyBytes = 4095) } to "maxBodyBytes",
                { ToolServerConfig(maxBodyBytes = 4 * 1024 * 1024 + 1) } to "maxBodyBytes",
                { ToolServerConfig(maxConnections = 0) } to "maxConnections",
                { ToolServerConfig(maxConnections = 17) } to "maxConnections",
                { ToolServerConfig(maxTurnedAway = 0) } to "maxTurnedAway",
                { ToolServerConfig(maxTurnedAway = 17) } to "maxTurnedAway",
                { ToolServerConfig(headerDeadlineMs = 999) } to "headerDeadlineMs",
                { ToolServerConfig(headerDeadlineMs = 60_001) } to "headerDeadlineMs",
                { ToolServerConfig(bodyDeadlineMs = 999) } to "bodyDeadlineMs",
                { ToolServerConfig(bodyDeadlineMs = 60_001) } to "bodyDeadlineMs",
                { ToolServerConfig(keepAliveMs = 999) } to "keepAliveMs",
                { ToolServerConfig(keepAliveMs = 300_001) } to "keepAliveMs",
                { ToolServerConfig(streamIntervalMs = 4_999) } to "streamIntervalMs",
                { ToolServerConfig(streamIntervalMs = 60_001) } to "streamIntervalMs",
                { ToolServerConfig(writeDeadlineMs = 999) } to "writeDeadlineMs",
                { ToolServerConfig(writeDeadlineMs = 60_001) } to "writeDeadlineMs",
            )
        for ((build, field) in refused) {
            val failure = assertThrows<IllegalArgumentException> { build() }
            assertEquals(field, failure.message?.substringBefore(' '), failure.message)
        }
    }
}
