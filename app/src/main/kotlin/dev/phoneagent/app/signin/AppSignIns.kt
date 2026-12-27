package dev.phoneagent.app.signin

import android.content.Context
import androidx.core.net.toUri
import dev.phoneagent.app.R
import dev.phoneagent.app.browser.BrowserPages
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.CallbackText
import dev.phoneagent.app.model.chatgpt.PLAN_USAGE_PAGE
import dev.phoneagent.app.model.chatgpt.PageOpener
import dev.phoneagent.app.model.chatgpt.SignInRuns
import dev.phoneagent.app.service.AppFront
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.holdPhoneForSignIn
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The process's ChatGPT sign-in attempts ([SignInRuns]), one holder per application object. */
internal object AppSignIns {
    private var instance: Pair<Context, SignInRuns>? = null

    /** Main thread only. */
    fun of(context: Context): SignInRuns {
        val app = context.applicationContext
        return instance?.takeIf { it.first === app }?.second
            ?: signInRuns(app, ModelServices.of(app)).also { instance = app to it }
    }
}

/** The sign-in attempts of [services] in [app], keeping its tasks away while one is under way. */
internal fun signInRuns(
    app: Context,
    services: ModelServices,
): SignInRuns =
    SignInRuns(
        scope = Tasks.scopeOf(app),
        signIns = services.chatGptSignIns,
        hold = { Tasks.of(app).holdPhoneForSignIn() },
        opener = frontOpener(AppFront.of(app), BrowserPages(app)),
        front = AppFront.of(app).state,
        callback = {
            CallbackText(app.getString(R.string.app_name), app.getString(R.string.sign_in_page_message))
        },
    )

/**
 * Opens pages with [pages] from the activity in front of the user ([front]); without one the browser
 * is not started ([OpenResult.LAUNCH_FAILED]), as the user is no longer looking.
 */
internal fun frontOpener(
    front: AppFront,
    pages: BrowserPages,
    io: CoroutineDispatcher = Dispatchers.IO,
    main: CoroutineDispatcher = Dispatchers.Main.immediate,
): PageOpener =
    PageOpener { url, opened ->
        // Asking the package manager about every browser takes a while on some phones.
        val facts = withContext(io) { pages.facts() }
        withContext(main) {
            val activity = front.activity
            val result = if (activity == null) OpenResult.LAUNCH_FAILED else pages.open(activity, url.toUri(), facts)
            if (result == OpenResult.OPENED) opened()
            result
        }
    }

/** Opens ChatGPT's page on how much of the plan this app used, in the user's browser. */
internal suspend fun openPlanUsage(context: Context): OpenResult {
    val app = context.applicationContext
    return frontOpener(AppFront.of(app), BrowserPages(app)).open(PLAN_USAGE_PAGE) {}
}

/**
 * Signs the user out of the ChatGPT sign-in [ref], with [delete] for good: first [tasks]' task that
 * uses it is stopped, and has stopped, so that nothing more is sent for it ([ModelServices.endSignIn]).
 */
internal suspend fun endSignIn(
    tasks: TaskController,
    services: ModelServices,
    ref: SecretRef,
    delete: Boolean,
): SignInEnded {
    val settings = (services.state.value as? SettingsState.Ready)?.settings
    tasks.stopUsing(ref, next = (settings?.mainCredential() as? Credential.ChatGptPlan)?.sessionRef)
    return services.endSignIn(ref, delete)
}
