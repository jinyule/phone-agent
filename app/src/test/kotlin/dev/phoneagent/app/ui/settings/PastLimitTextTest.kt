package dev.phoneagent.app.ui.settings

import dev.phoneagent.app.R
import dev.phoneagent.app.model.setup.CheckReport
import dev.phoneagent.app.model.setup.PastReplyLimit
import dev.phoneagent.app.model.setup.ReplyLimitKind
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.openai.PastLimit
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep
import dev.phoneagent.core.model.openai.ReplyLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** How a trial reply past a limit is written: which limit, and its size in the largest whole unit. */
class PastLimitTextTest {
    @Test
    fun eachLimitHasItsOwnText() {
        assertEquals(R.string.result_line_too_long, pastLimitText(ReplyLimitKind.LINE))
        assertEquals(R.string.result_reply_too_long, pastLimitText(ReplyLimitKind.REPLY))
    }

    @Test
    fun aSizeIsWrittenInTheLargestUnitItIsAWholeNumberOf() {
        assertEquals(SizeText(R.string.size_mib, 16), sizeText(16L * MIB))
        assertEquals(SizeText(R.string.size_kib, 64), sizeText(64L * KIB))
        assertEquals(SizeText(R.string.size_kib, 1025), sizeText(MIB + KIB))
        assertEquals(SizeText(R.string.size_bytes, 64L * KIB + 1), sizeText(64L * KIB + 1))
    }

    @Test
    fun theFailedStepCarriesTheLimitItsResultNames() {
        val past = PastLimit(ReplyLimit.LINE, 16L * MIB)
        val failed = ProbeResult.Failed(ProbeStep.TOOL_CALL, ModelErrorKind.BAD_RESPONSE, "bad", pastLimit = past)
        val shown = PastReplyLimit(ReplyLimitKind.LINE, 16L * MIB)
        assertEquals(listOf(null, shown), stepsOf(CheckReport.of(failed)).map { it.pastLimit })
        val other = stepsOf(CheckReport.of(failed.copy(pastLimit = null)))
        assertNull(other.last().pastLimit)
    }

    @Test
    fun aFailurePastALimitShowsTheLimitInPlaceOfTheFixedText() {
        val past = PastLimit(ReplyLimit.REPLY, 32L * MIB)
        val failed = ProbeResult.Failed(ProbeStep.TOOL_CALL, ModelErrorKind.BAD_RESPONSE, "bad", pastLimit = past)
        assertNull(stepsOf(CheckReport.of(failed)).last().message)
        assertEquals("bad", stepsOf(CheckReport.of(failed.copy(pastLimit = null))).last().message)
    }

    private companion object {
        const val KIB = 1024L
        const val MIB = 1024L * KIB
    }
}
