package dev.phoneagent.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerService
import dev.phoneagent.app.ui.chat.ChatActions
import dev.phoneagent.app.ui.chat.ChatScreen
import dev.phoneagent.app.ui.chat.ChatViewModel
import dev.phoneagent.app.ui.chat.MuteHint
import dev.phoneagent.app.ui.chat.MutedApps
import dev.phoneagent.app.ui.computer.ComputerScreen
import dev.phoneagent.app.ui.computer.ComputerViewModel
import dev.phoneagent.app.ui.settings.ModelSettingsScreen
import dev.phoneagent.app.ui.settings.ModelSettingsViewModel
import dev.phoneagent.app.ui.settings.OFFERS_PLAN
import dev.phoneagent.app.ui.settings.PlanSection
import dev.phoneagent.app.ui.settings.PlanViewModel
import dev.phoneagent.app.ui.setup.SetupBanner
import dev.phoneagent.app.ui.setup.SetupDestination
import dev.phoneagent.app.ui.setup.SetupViewModel
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val settings: ModelSettingsViewModel by viewModels { ModelSettingsViewModel.Factory }
    private val plan: PlanViewModel by viewModels { PlanViewModel.Factory }
    private val chat: ChatViewModel by viewModels { ChatViewModel.Factory }
    private val setup: SetupViewModel by viewModels { SetupViewModel.Factory }
    private val computer: ComputerViewModel by viewModels { ComputerViewModel.Factory }

    /** The page an intent asked for ([EXTRA_PAGE], [EXTRA_OPEN_SETUP]), until the tabs have opened it. */
    private val asked = mutableStateOf<Destination?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A recreated activity stays on the page the user was on.
        if (savedInstanceState == null) asked.value = pageOf(intent)
        setContent {
            MaterialTheme {
                AppRoot(chat, settings, if (OFFERS_PLAN) plan else null, setup, computer, asked)
            }
        }
    }

    /**
     * An intent asking for a page ([EXTRA_PAGE], [EXTRA_OPEN_SETUP]) opens it, also while the app is
     * open. It opens the app as [onStart] does: one that comes while the app shows already, which
     * goes through no start, starts the MCP server's service all the same ([startServerIfOn]).
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        asked.value = pageOf(intent)
        startServerIfOn()
    }

    /** The app opening starts the MCP server's service when its setting is on ([startServerIfOn]). */
    override fun onStart() {
        super.onStart()
        startServerIfOn()
    }

    /**
     * Starts the MCP server's service when its setting is on, once the app is visible: the app
     * opening, as it comes to the front ([onStart]) or is opened while in front ([onNewIntent], how
     * the shell has it start after turning the setting on), is one of the two places it starts (the
     * other is the setting turned on on the computer page); a foreground service may start only
     * while the app is visible, so never at boot. Started again while it runs, it goes on as it was.
     */
    private fun startServerIfOn() {
        lifecycleScope.launch {
            if (ToolServerHub
                    .of(
                        this@MainActivity,
                    ).settingOn()
            ) {
                withStarted { ToolServerService.start(this@MainActivity) }
            }
        }
    }

    companion object {
        /** An extra: `true` opens the setup page (the pairing notification's tap). */
        const val EXTRA_OPEN_SETUP: String = "dev.phoneagent.extra.OPEN_SETUP"
    }
}

/**
 * The extra of an intent for [MainActivity] that names the page it opens: [PAGE_COMPUTER], or
 * none (the page the app was on, the chat when it starts). [MainActivity.EXTRA_OPEN_SETUP] asks
 * for the setup.
 */
internal const val EXTRA_PAGE = "dev.phoneagent.extra.PAGE"

/** [EXTRA_PAGE] for the computer page. */
internal const val PAGE_COMPUTER = "computer"

private fun pageOf(intent: Intent?): Destination? =
    when {
        intent?.getStringExtra(EXTRA_PAGE) == PAGE_COMPUTER -> Destination.COMPUTER
        intent?.getBooleanExtra(MainActivity.EXTRA_OPEN_SETUP, false) == true -> Destination.SETUP
        else -> null
    }

/** The app's destinations, as tabs in this order, with their [label]s. */
internal enum class Destination(
    @param:StringRes val label: Int,
) {
    CHAT(R.string.nav_chat),
    MODELS(R.string.nav_models),
    SETUP(R.string.nav_setup),
    COMPUTER(R.string.nav_computer),
}

/**
 * The shell: the chat with the task (where it opens), the model settings, the phone setup and the
 * computer page. While the setup is not done, a banner on the chat says so and opens it. A page
 * [asked] for is opened, and [asked] cleared. Back from any page but the chat returns to the chat;
 * back from the chat leaves the app. The keyboard
 * shrinks the page from below (the activity is `adjustResize`, the page pads for the IME), so the
 * composer rides on the keyboard while the tabs stay under the status bar. A ChatGPT sign-in under
 * way ends when the user goes from the model settings to another page, not when the activity goes
 * while they are in the browser. [plan] is `null` where signing in with ChatGPT is not offered.
 */
@Suppress("LongParameterList") // One view model for each page, and the page asked for.
@Composable
private fun AppRoot(
    chat: ChatViewModel,
    settings: ModelSettingsViewModel,
    plan: PlanViewModel?,
    setup: SetupViewModel,
    computer: ComputerViewModel,
    asked: MutableState<Destination?>,
) {
    var destination by rememberSaveable { mutableStateOf(Destination.CHAT) }
    val page = asked.value
    LaunchedEffect(page) {
        if (page != null) {
            destination = page
            asked.value = null
        }
    }
    LaunchedEffect(destination, plan) { if (destination != Destination.MODELS) plan?.leave() }
    BackHandler(enabled = destination != Destination.CHAT) { destination = Destination.CHAT }
    Scaffold { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding(),
        ) {
            PrimaryTabRow(selectedTabIndex = destination.ordinal) {
                Destination.entries.forEach { tab ->
                    Tab(
                        selected = destination == tab,
                        onClick = { destination = tab },
                        text = { Text(stringResource(tab.label)) },
                    )
                }
            }
            when (destination) {
                Destination.CHAT -> {
                    SetupBanner(setup) { destination = Destination.SETUP }
                    ChatDestination(chat) { destination = Destination.MODELS }
                }

                Destination.MODELS -> {
                    SettingsDestination(settings, plan)
                }

                Destination.SETUP -> {
                    SetupDestination(setup)
                }

                Destination.COMPUTER -> {
                    ComputerDestination(computer)
                }
            }
        }
    }
}

/**
 * The chat, under a line naming the apps an agent display may have left muted, and saying when this
 * phone does not let the helper mute apps. The first command asks for the notification permission
 * (API 33+) where it is not granted: the task's notification is how the user reaches it, Stop
 * included, while the agent drives the screen. The task runs whatever the answer. An answer may
 * move the app's task to the back first ([ChatViewModel.answer]: an approval, or a handoff the
 * user says is done, of a task on the main display, which acts there next).
 */
@Composable
private fun ChatDestination(
    viewModel: ChatViewModel,
    onModels: () -> Unit,
) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val muted by viewModel.muted.collectAsStateWithLifecycle(MuteHint())
    val context = LocalContext.current
    val activity = LocalActivity.current
    // What is sent waits for the answer to the notification permission, so the dialog is gone before
    // the task looks at the screen; granted or not, it then goes.
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            waiting?.let(viewModel::send)
            waiting = null
        }
    val actions =
        remember(viewModel, activity) {
            object : ChatActions by viewModel {
                override fun answer(
                    task: TaskId?,
                    id: PromptId,
                    reply: UserReply,
                ) {
                    viewModel.answer(task, id, reply) { activity?.moveTaskToBack(true) == true }
                }

                override fun send(text: String) {
                    val ask =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                            PackageManager.PERMISSION_GRANTED
                    if (ask) {
                        waiting = text
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        viewModel.send(text)
                    }
                }
            }
        }
    MutedApps(muted)
    ChatScreen(view, actions, onModels)
}

@Composable
private fun ComputerDestination(viewModel: ComputerViewModel) {
    val page by viewModel.page.collectAsStateWithLifecycle()
    ComputerScreen(page, viewModel)
}

@Composable
private fun SettingsDestination(
    viewModel: ModelSettingsViewModel,
    plan: PlanViewModel?,
) {
    val state by viewModel.settings.collectAsStateWithLifecycle()
    val form by viewModel.form.collectAsStateWithLifecycle()
    val run by viewModel.run.collectAsStateWithLifecycle()
    ModelSettingsScreen(state, form, run, viewModel, plan = plan?.let { { PlanDestination(it) } })
}

/** The ChatGPT part of the model settings, its sign-ins read again each time it comes up. */
@Composable
private fun PlanDestination(viewModel: PlanViewModel) {
    val page by viewModel.page.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.refresh() }
    PlanSection(page, viewModel)
}
