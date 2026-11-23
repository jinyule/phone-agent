package dev.phoneagent.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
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
import dev.phoneagent.app.ui.chat.MutedApps
import dev.phoneagent.app.ui.settings.ModelSettingsScreen
import dev.phoneagent.app.ui.settings.ModelSettingsViewModel
import dev.phoneagent.app.ui.setup.SetupBanner
import dev.phoneagent.app.ui.setup.SetupDestination
import dev.phoneagent.app.ui.setup.SetupViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val settings: ModelSettingsViewModel by viewModels { ModelSettingsViewModel.Factory }
    private val chat: ChatViewModel by viewModels { ChatViewModel.Factory }
    private val setup: SetupViewModel by viewModels { SetupViewModel.Factory }

    /** Set by an intent that asks for the setup page ([EXTRA_OPEN_SETUP]); read by [AppRoot]. */
    private val openSetup = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) opened(intent)
        setContent {
            MaterialTheme {
                AppRoot(chat, settings, setup, openSetup)
            }
        }
    }

    /**
     * Starts the MCP server's service when its setting is on: the app opening is one of the two
     * places it starts (the other is the setting turned on); a foreground service may start only
     * while the app is visible, so never at boot.
     */
    override fun onStart() {
        super.onStart()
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        opened(intent)
    }

    private fun opened(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_SETUP, false) == true) openSetup.value = true
    }

    companion object {
        /** An extra: `true` opens the setup page (the pairing notification's tap). */
        const val EXTRA_OPEN_SETUP: String = "dev.phoneagent.extra.OPEN_SETUP"
    }
}

/** The app's destinations, as tabs. */
internal enum class Destination {
    CHAT,
    MODELS,
    SETUP,
}

/**
 * The shell: the chat with the task (where it opens), the model settings and the phone setup.
 * While the setup is not done, a banner on the chat says so and opens it. Back from the model
 * settings or the setup returns to the chat; back from the chat leaves the app. The keyboard
 * shrinks the page from below (the activity is `adjustResize`, the page pads for the IME), so the
 * composer rides on the keyboard while the tabs stay under the status bar. [openSetup] set to
 * `true` (an intent with [MainActivity.EXTRA_OPEN_SETUP]) goes to the setup once.
 */
@Composable
private fun AppRoot(
    chat: ChatViewModel,
    settings: ModelSettingsViewModel,
    setup: SetupViewModel,
    openSetup: MutableState<Boolean> = remember { mutableStateOf(false) },
) {
    var destination by rememberSaveable { mutableStateOf(Destination.CHAT) }
    LaunchedEffect(openSetup.value) {
        if (openSetup.value) {
            destination = Destination.SETUP
            openSetup.value = false
        }
    }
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
                Tab(
                    selected = destination == Destination.CHAT,
                    onClick = { destination = Destination.CHAT },
                    text = { Text(stringResource(R.string.nav_chat)) },
                )
                Tab(
                    selected = destination == Destination.MODELS,
                    onClick = { destination = Destination.MODELS },
                    text = { Text(stringResource(R.string.nav_models)) },
                )
                Tab(
                    selected = destination == Destination.SETUP,
                    onClick = { destination = Destination.SETUP },
                    text = { Text(stringResource(R.string.nav_setup)) },
                )
            }
            when (destination) {
                Destination.CHAT -> {
                    SetupBanner(setup) { destination = Destination.SETUP }
                    ChatDestination(chat) { destination = Destination.MODELS }
                }

                Destination.MODELS -> {
                    SettingsDestination(settings)
                }

                Destination.SETUP -> {
                    SetupDestination(setup)
                }
            }
        }
    }
}

/**
 * The chat, under a line naming the apps a lost agent display may have left muted. The first
 * command asks for the notification permission (API 33+) where it is not granted: the task's
 * notification is how the user reaches it, Stop included, while the agent drives the screen. The
 * task runs whatever the answer.
 */
@Composable
private fun ChatDestination(
    viewModel: ChatViewModel,
    onModels: () -> Unit,
) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val muted by viewModel.muted.collectAsStateWithLifecycle(emptyList())
    val context = LocalContext.current
    // What is sent waits for the answer to the notification permission, so the dialog is gone before
    // the task looks at the screen; granted or not, it then goes.
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            waiting?.let(viewModel::send)
            waiting = null
        }
    val actions =
        remember(viewModel) {
            object : ChatActions by viewModel {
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
private fun SettingsDestination(viewModel: ModelSettingsViewModel) {
    val state by viewModel.settings.collectAsStateWithLifecycle()
    val form by viewModel.form.collectAsStateWithLifecycle()
    val run by viewModel.run.collectAsStateWithLifecycle()
    ModelSettingsScreen(state, form, run, viewModel)
}
