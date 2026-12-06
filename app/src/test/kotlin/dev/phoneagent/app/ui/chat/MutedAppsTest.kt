@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.ui.chat

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.res.Configuration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.adapters.surface.ready
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.Locale

/**
 * The apps a display lost with its helper may have left muted, as the chat names them: by label,
 * else by package name, until a helper comes again.
 */
@RunWith(AndroidJUnit4::class)
class MutedAppsTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val task = TaskId("t1")
    private val store = ViewModelStore()

    @After
    fun cleared() {
        store.clear()
    }

    private fun install(
        pkg: String,
        label: String,
    ) {
        shadowOf(app.packageManager).installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo =
                    ApplicationInfo().apply {
                        packageName = pkg
                        nonLocalizedLabel = label
                    }
            },
        )
    }

    /** The app's displays over [source], com.mail and com.gone started on [task]'s display. */
    private suspend fun TestScope.mutedOn(source: FakeSource): HelperSurfaces {
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(FakeHelperCore(pid = 100))
        runCurrent()
        surfaces.ready(task)
        surfaces.started(task, "com.mail")
        surfaces.started(task, "com.gone")
        return surfaces
    }

    @Test
    fun appsAreNamedByTheirLabelElseTheirPackageNameInOrder() =
        runTest {
            install("com.mail", "Mail")
            install("com.blank", "  ")
            install("com.atlas", "atlas")

            val names =
                AppNames(
                    app,
                    StandardTestDispatcher(testScheduler),
                ).of(setOf("com.mail", "com.gone", "com.blank", "com.atlas"))

            assertEquals(listOf("atlas", "com.blank", "com.gone", "Mail"), names)
        }

    @Test
    fun theNamesFollowTheAppsLeftMutedUntilAHelperComesAgain() =
        runTest {
            install("com.mail", "Mail")
            val source = FakeSource()
            val surfaces = mutedOn(source)
            val got = mutableListOf<List<String>>()
            val names = AppNames(app, StandardTestDispatcher(testScheduler))
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                mutedApps(surfaces, names).collect {
                    got +=
                        it
                }
            }
            runCurrent()

            source.connect(null)
            runCurrent()
            source.connect(FakeHelperCore(pid = 101))
            runCurrent()

            assertEquals(listOf(emptyList(), listOf("com.gone", "Mail"), emptyList<String>()), got)
        }

    @Test
    fun theChatsViewModelNamesTheAppsOfTheAppsOwnDisplays() =
        runTest {
            install("com.mail", "Mail")
            val source = FakeSource()
            val surfaces = mutedOn(source)
            AppSurfaces.install(app, surfaces)
            val extras = MutableCreationExtras().apply { set(APPLICATION_KEY, app) }
            val chat = ViewModelProvider.create(store, ChatViewModel.Factory, extras)[ChatViewModel::class]

            source.connect(null)
            runCurrent()

            val named = runBlocking { withTimeout(WAIT_MS) { chat.muted.first { it.isNotEmpty() } } }
            assertEquals(listOf("com.gone", "Mail"), named)
        }

    @Test
    fun theHintNamesEachAppInEachLanguageAndIsGoneWithoutAny() {
        val chinese = Configuration(app.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val inChinese = app.createConfigurationContext(chinese)
        var names by mutableStateOf(listOf("Mail", "com.gone"))
        compose.setContent { MutedApps(names) }

        compose.onNodeWithText(app.getString(R.string.muted_apps, "Mail, com.gone")).assertExists()
        names = emptyList()
        compose.waitForIdle()

        compose.onNodeWithText(app.getString(R.string.muted_apps, ""), substring = true).assertDoesNotExist()
        val english = listOf(app.getString(R.string.muted_apps_separator), app.getString(R.string.muted_apps, "~"))
        val zh =
            listOf(inChinese.getString(R.string.muted_apps_separator), inChinese.getString(R.string.muted_apps, "~"))
        assertEquals(listOf(", ", "、"), listOf(english[0], zh[0]))
        assertTrue("$english $zh", english[1].startsWith("~ ") && zh[1].startsWith("~ ") && english[1] != zh[1])
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
