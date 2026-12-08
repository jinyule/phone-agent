package dev.phoneagent.core.ports

import dev.phoneagent.core.testing.ScriptedScreen.Companion.snapshotOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** What a check that judges only the read answers for each way the port found the aim. */
class ActionCheckTest {
    private val read = snapshotOf("e1")

    @Test
    fun `a check that does not judge the match lets only an exact one through, as it answers it`() =
        runTest {
            val asked = mutableListOf<ScreenSnapshot>()
            val checks =
                mapOf(
                    "agrees" to ActionCheck { seen -> true.also { asked += seen } },
                    "refuses" to ActionCheck { seen -> false.also { asked += seen } },
                    "unchecked" to ActionCheck.UNCHECKED,
                )

            val answers = checks.mapValues { (_, check) -> TouchMatch.entries.map { check.proceed(read, it) } }

            assertEquals(
                mapOf(
                    "agrees" to listOf(true, false),
                    "refuses" to listOf(false, false),
                    "unchecked" to listOf(true, false),
                ),
                answers,
            )
            assertEquals(listOf(read, read), asked, "asked for the exact match only")
        }
}
