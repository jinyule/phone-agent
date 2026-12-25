package dev.phoneagent.app.release

import dev.phoneagent.app.ui.settings.OFFERS_PLAN
import org.junit.Assert.assertFalse
import org.junit.Test

/** Signing in with ChatGPT is offered in debug builds only. */
class ReleaseOffersNoPlanTest {
    @Test
    fun theReleaseSettingsDoNotOfferChatGpt() = assertFalse(OFFERS_PLAN)
}
