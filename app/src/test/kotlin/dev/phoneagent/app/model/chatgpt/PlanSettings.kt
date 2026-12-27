package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.openai.ProviderPresets

/** Where the tests keep their sign-in. */
internal val PLAN_REF = SecretRef("chatgpt/test-1")

/** The main model of [planSettings]. */
internal val PLAN_MODEL = ModelId("test-plan-model")

/** Settings whose main model is a ChatGPT plan's, signed in under [PLAN_REF]. */
internal fun planSettings(): ModelSettings {
    val id = ProviderId("chatgpt")
    val profile = ProviderPresets.CHATGPT.profile(id, Credential.ChatGptPlan(PLAN_REF))
    val models = listOf(StoredModel(PLAN_MODEL, SettingsFixtures.verified))
    return SettingsFixtures.settings(
        providers = listOf(SettingsFixtures.provider(profile, models)),
        roles = mapOf(ModelRole.MAIN to RoleBinding(id, PLAN_MODEL)),
    )
}
