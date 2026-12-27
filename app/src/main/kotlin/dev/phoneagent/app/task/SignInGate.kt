package dev.phoneagent.app.task

import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.ChatGptSignIns
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.core.model.Credential

/**
 * What keeps a task whose main model uses [credential] from starting or going on: a ChatGPT sign-in
 * no request can go out with now, as its record says ([ChatGptSignIns.access]; nothing is sent to
 * find out). `null` for any other credential, and for a sign-in that is good. A sign-in that ends
 * later is told by the request that fails.
 */
internal suspend fun ModelServices.problemFor(credential: Credential): TaskProblem? {
    val plan = credential as? Credential.ChatGptPlan ?: return null
    return when (chatGptSignIns.access(plan.sessionRef)) {
        PlanAccess.READY -> null
        PlanAccess.PLAN_OFF -> TaskProblem.PLAN_DISABLED
        PlanAccess.SIGN_IN_NEEDED -> TaskProblem.SIGN_IN_NEEDED
        PlanAccess.UNREADABLE -> TaskProblem.SIGN_IN_UNREADABLE
    }
}
