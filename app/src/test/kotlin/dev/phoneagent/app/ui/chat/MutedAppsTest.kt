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
import dev.phoneagent.app.helper.MuteAnswer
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
 * The apps a display lost with its helper or a release may have left muted, as the chat names
 * them: by label, else by package name, until another helper comes; and, on the same line, that
 * this phone does not let the helper mute apps.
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
                        it.names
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
    fun theNamesAlsoHoldTheAppsAReleaseCouldNotUnmute() =
        runTest {
            install("com.mail", "Mail")
            val source = FakeSource()
            val helper = FakeHelperCore(pid = 100)
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(helper)
            runCurrent()
            val names = AppNames(app, StandardTestDispatcher(testScheduler))
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.muteAnswer = { _, muted -> if (muted) MuteAnswer.DONE else MuteAnswer.UNCERTAIN }

            surfaces.release(task)
            val released = mutedApps(surfaces, names).first().names
            surfaces.ready(task)
            surfaces.started(task, "com.gone")
            source.connect(null)
            runCurrent()
            val lostToo = mutedApps(surfaces, names).first().names
            source.connect(FakeHelperCore(pid = 101))
            runCurrent()

            assertEquals(listOf("Mail"), released)
            assertEquals(listOf("com.gone", "Mail"), lostToo)
            assertEquals(emptyList<String>(), mutedApps(surfaces, names).first().names)
        }

    @Test
    fun aMuteTheSystemDroppedIsToldAndStaysWhenTheHelperChanges() =
        runTest {
            val source = FakeSource()
            val helper = FakeHelperCore(pid = 100)
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(helper)
            runCurrent()
            val names = AppNames(app, StandardTestDispatcher(testScheduler))
            surfaces.ready(task)
            surfaces.started(task, "com.mail")
            val muted = mutedApps(surfaces, names).first()
            helper.muteAnswer = { _, _ -> MuteAnswer.IGNORED }
            surfaces.started(task, "com.gone")
            val dropped = mutedApps(surfaces, names).first()
            source.connect(FakeHelperCore(pid = 101))
            runCurrent()

            assertEquals(
                listOf(MuteHint(), MuteHint(unavailable = true), MuteHint(unavailable = true)),
                listOf(muted, dropped, mutedApps(surfaces, names).first()),
            )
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

            val named = runBlocking { withTimeout(WAIT_MS) { chat.muted.first { it.names.isNotEmpty() } } }
            assertEquals(listOf("com.gone", "Mail"), named.names)
        }

    @Test
    fun theHintNamesEachAppInEachLanguageAndIsGoneWithoutAny() {
        val chinese = Configuration(app.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val inChinese = app.createConfigurationContext(chinese)
        var names by mutableStateOf(listOf("Mail", "com.gone"))
        compose.setContent { MutedApps(MuteHint(names)) }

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

    @Test
    fun aPhoneThatDoesNotLetTheHelperMuteIsSaidOnTheSameLineInEachLanguage() {
        val chinese = Configuration(app.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val inChinese = app.createConfigurationContext(chinese)
        val mail = app.getString(R.string.muted_apps, "Mail")
        val unavailable = app.getString(R.string.mute_unavailable)
        var hint by mutableStateOf(MuteHint(unavailable = true))
        compose.setContent { MutedApps(hint) }

        compose.onNodeWithText(unavailable).assertExists()
        hint = MuteHint(listOf("Mail"), unavailable = true)
        compose.waitForIdle()
        compose.onNodeWithText("$mail $unavailable").assertExists()
        hint = MuteHint(listOf("Mail"))
        compose.waitForIdle()
        compose.onNodeWithText(mail).assertExists()
        compose.onNodeWithText(unavailable, substring = true).assertDoesNotExist()
        val zh = listOf(R.string.mute_unavailable, R.string.mute_hint_separator).map { inChinese.getString(it) }
        assertEquals(" ", app.getString(R.string.mute_hint_separator))
        assertTrue("$unavailable $zh", zh[0].isNotBlank() && zh[0] != unavailable && zh[1].isEmpty())
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
