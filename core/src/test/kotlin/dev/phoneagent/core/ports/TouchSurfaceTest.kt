package dev.phoneagent.core.ports

import dev.phoneagent.core.ids.SnapshotId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows

class TouchSurfaceTest {
    private val brief =
        ScreenSnapshot(
            SnapshotId("s1"),
            SurfaceRef(0, SurfaceKind.AGENT),
            "com.example",
            null,
            listOf(UiElement(ElementRef("e1"), ElementRole.TEXT, bounds = Bounds(0, 0, 1, 1))),
            null,
            TreeQuality.GOOD,
            emptySet(),
            "f",
        )

    /** The session log encodes defaults. */
    private val withDefaults = Json { encodeDefaults = true }

    @Test
    fun `each side is at least 64 px, the slop not negative and the long-press time positive`() {
        val errors =
            listOf(
                { TouchSurface(0, 2400, 24, 400) },
                { TouchSurface(1080, -1, 24, 400) },
                { TouchSurface(63, 2400, 24, 400) },
                { TouchSurface(1080, 63, 24, 400) },
                { TouchSurface(1080, 2400, -1, 400) },
                { TouchSurface(1080, 2400, 24, 0) },
            ).map { assertThrows<IllegalArgumentException> { it() }.message }
        assertAll(
            {
                assertEquals(
                    listOf(
                        "TouchSurface size must be at least 64 px a side, got 0x2400",
                        "TouchSurface size must be at least 64 px a side, got 1080x-1",
                        "TouchSurface size must be at least 64 px a side, got 63x2400",
                        "TouchSurface size must be at least 64 px a side, got 1080x63",
                        "TouchSurface.touchSlopPx must be >= 0, got -1",
                        "TouchSurface.longPressTimeoutMs must be > 0, got 0",
                    ),
                    errors,
                )
            },
            { assertEquals(0, TouchSurface(64, 64, 0, 1).touchSlopPx) },
        )
    }

    @Test
    fun `a snapshot's touch is left out when unknown, round-trips when known, and is unknown when absent`() {
        val encoded = withDefaults.encodeToString(brief)
        val touched = brief.copy(touch = TouchSurface(1080, 2400, 24, 400))
        val touchedEncoded = withDefaults.encodeToString(touched)
        assertAll(
            { assertNull(brief.touch) },
            { assertFalse("touch" in encoded, encoded) },
            { assertEquals(brief, Json.decodeFromString<ScreenSnapshot>(encoded)) },
            {
                assertEquals(
                    encoded.dropLast(1) +
                        ""","touch":{"widthPx":1080,"heightPx":2400,"touchSlopPx":24,"longPressTimeoutMs":400}}""",
                    touchedEncoded,
                )
            },
            { assertEquals(touched, withDefaults.decodeFromString<ScreenSnapshot>(touchedEncoded)) },
        )
    }

    @Test
    fun `a log with a touch out of range does not decode`() {
        val bad =
            withDefaults.encodeToString(brief).dropLast(1) +
                ""","touch":{"widthPx":1080,"heightPx":2400,"touchSlopPx":-3,"longPressTimeoutMs":400}}"""
        val error = assertThrows<SerializationException> { Json.decodeFromString<ScreenSnapshot>(bad) }
        assertTrue("'TouchSurface.touchSlopPx must be >= 0, got -3'" in error.message.orEmpty(), error.message)
        assertThrows<SerializationException> {
            Json.decodeFromString<ScreenSnapshot>(bad.replace(""""longPressTimeoutMs":400""", ""))
        }
    }

    @Test
    fun `how often the main display samples a gesture is at least a millisecond, however slow`() {
        val errors =
            listOf(0, -1, Int.MIN_VALUE).map {
                assertThrows<IllegalArgumentException>("$it") { PHONE.copy(gestureSampleMs = it) }
            }
        assertAll(
            {
                assertEquals(
                    listOf(0, -1, Int.MIN_VALUE).map { "TouchSurface.gestureSampleMs must be > 0, got $it" },
                    errors.map { it.message },
                )
            },
            { assertEquals(1, PHONE.copy(gestureSampleMs = 1).gestureSampleMs) },
            { assertEquals(Int.MAX_VALUE, PHONE.copy(gestureSampleMs = Int.MAX_VALUE).gestureSampleMs) },
            { assertNull(PHONE.gestureSampleMs) },
        )
    }

    @Test
    fun `the sample is written when known, and a log without it, or with it out of range, decodes as before`() {
        val sampled = brief.copy(touch = PHONE.copy(gestureSampleMs = 66))
        val encoded = withDefaults.encodeToString(sampled)
        val touched =
            withDefaults.encodeToString(brief).dropLast(1) +
                ""","touch":{"widthPx":1080,"heightPx":2400,"touchSlopPx":24,"longPressTimeoutMs":400"""
        val zero = touched + ""","gestureSampleMs":0}}"""
        val error = assertThrows<SerializationException> { Json.decodeFromString<ScreenSnapshot>(zero) }
        val message = "'TouchSurface.gestureSampleMs must be > 0, got 0'"
        assertAll(
            { assertEquals(touched + ""","gestureSampleMs":66}}""", encoded) },
            { assertEquals(sampled, Json.decodeFromString<ScreenSnapshot>(encoded)) },
            { assertEquals(PHONE, Json.decodeFromString<ScreenSnapshot>("$touched}}").touch) },
            { assertTrue(message in error.message.orEmpty(), error.message) },
        )
    }
}

private val PHONE = TouchSurface(1080, 2400, 24, 400)
