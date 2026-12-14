package dev.phoneagent.app.task

import android.content.Context
import android.content.res.Configuration
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.SettingsProblem
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.app.ui.settings.settingsProblemText
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.assembly.DEFAULT_GUESSED_WINDOW_TOKENS
import dev.phoneagent.core.assembly.ProductAssembly
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.PolicyRulesRecorded
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import dev.phoneagent.core.tool.StepState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

/** How the app starts its tasks: the product's names, the model, the session directory and its log. */
@RunWith(AndroidJUnit4::class)
class AppTasksTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val services by lazy { ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher()) }
    private val sessions get() = File(context.filesDir, "sessions")

    private fun save(settings: ModelSettings) =
        File(
            context.filesDir,
            ModelSettingsFile.NAME,
        ).writeText(Json.encodeToString(serializer<ModelSettings>(), settings))

    /** A main model on a local server that needs no key. */
    private val keyless: ModelSettings =
        SettingsFixtures.settings(
            providers = listOf(SettingsFixtures.provider(profile = SettingsFixtures.local)),
            roles = mapOf(ModelRole.MAIN to RoleBinding(SettingsFixtures.local.id, SettingsFixtures.MAIN)),
        )

    private fun problemOfStarting(): TaskProblem? =
        runBlocking {
            val job = SupervisorJob()
            try {
                AppTaskLauncher(context, services).start(CoroutineScope(job), TaskOptions())
                null
            } catch (unavailable: TaskUnavailableException) {
                unavailable.reason
            } finally {
                job.cancelAndJoin()
            }
        }

    /**
     * Core's tests share these names: the live import takes them for the ones a phone's policy judged
     * with, which its log does not say. A name or a translation changed in the resources is changed
     * there too. This pins the debug variant; `ReleaseProductOwnersTest` pins the release one.
     */
    @Test
    fun theProductKnowsThisAppByItsPackageAndEveryNameItIsShownUnderAsCoreTestsTakeThem() {
        val config = productConfig(context)
        assertEquals(PRODUCT_OWN_PACKAGES, config.ownPackages)
        assertEquals(PRODUCT_OWN_LABELS, config.ownLabels)
    }

    /**
     * What a task is assembled with, not only what [productConfig] gives: a call site that changed
     * the owners on the way (an argument more, a copy) would judge the phone's screens with names
     * core's tests do not take.
     */
    @Test
    fun aTaskIsAssembledWithTheAppsOwnPackagesAndLabelsAsCoreTestsTakeThem() =
        runBlocking {
            save(keyless)
            val given = mutableListOf<ProductConfig>()
            val launcher =
                AppTaskLauncher(context, services, assembler = { model, config ->
                    given += config
                    assemble(model, config)
                })
            val job = SupervisorJob()
            launcher.start(CoroutineScope(job), TaskOptions())
            job.cancelAndJoin()
            assertEquals(listOf(PRODUCT_OWN_PACKAGES), given.map { it.ownPackages })
            assertEquals(listOf(PRODUCT_OWN_LABELS), given.map { it.ownLabels })
        }

    /**
     * A main model whose window is the default nothing named is pruned as if its window were the
     * product's guessed one; a window from anywhere else, or saved before sources were kept, is
     * pruned at its own size.
     */
    @Test
    fun aTaskPrunesByTheGuessedWindowOnlyWhenTheMainModelsWindowIsTheDefault() =
        runBlocking {
            val window = 128_000
            val sources = WindowSource.entries + null
            val seen =
                sources.map { source ->
                    save(
                        keyless.copy(
                            providers =
                                listOf(
                                    SettingsFixtures.provider(
                                        profile = SettingsFixtures.local,
                                        models =
                                            listOf(
                                                StoredModel(
                                                    SettingsFixtures.MAIN,
                                                    SettingsFixtures.verified.copy(contextTokens = window),
                                                    source,
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                    )
                    services.reload()
                    val built = mutableListOf<ProductAssembly>()
                    val launcher =
                        AppTaskLauncher(context, services, assembler = { model, config ->
                            assemble(model, config).also { built += it }
                        })
                    val job = SupervisorJob()
                    launcher.start(CoroutineScope(job), TaskOptions())
                    job.cancelAndJoin()
                    built.single().pruneWindowTokens
                }
            assertEquals(
                sources.associateWith { if (it == WindowSource.DEFAULT) DEFAULT_GUESSED_WINDOW_TOKENS else window },
                sources.zip(seen).toMap(),
            )
        }

    @Test
    fun withoutAModelNoTaskStarts() {
        assertEquals(TaskProblem.NO_MODEL, problemOfStarting())
        File(context.filesDir, ModelSettingsFile.NAME).writeText("{ not json")
        runBlocking { services.reload() }
        assertEquals(TaskProblem.NO_MODEL, problemOfStarting())
    }

    @Test
    fun savedSettingsWithTheKeyInTheMainModelsNameStartNoTask() {
        val ref = SecretRef("api-key/custom/saved")
        // A port nothing listens on: if a task did start, its model would reach nobody.
        val gateway = SettingsFixtures.gateway.copy(baseUrl = "http://127.0.0.1:1", credential = Credential.ApiKey(ref))
        val main = ModelId("model-sk-test-not-a-real-key")
        save(
            SettingsFixtures.anthropic(
                profile = gateway,
                models = listOf(StoredModel(main, SettingsFixtures.verified.copy(contextTokens = 200_000))),
                roles = mapOf(ModelRole.MAIN to RoleBinding(gateway.id, main)),
            ),
        )
        services.credentials.put(ref, "sk-test-not-a-real-key")
        assertEquals(TaskProblem.NO_MODEL, problemOfStarting())
        val broken = services.state.value as SettingsState.Broken
        assertEquals(SettingsProblemKind.KEY_IN_SETTINGS, broken.problem.kind)
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val shown =
            listOf(context, context.createConfigurationContext(chinese)).map {
                it.getString(settingsProblemText(broken.problem.kind))
            }
        assertEquals(listOf(true, true), listOf(shown[0].contains("API key"), shown[1].contains("API key")))
        assertTrue(shown.toString(), shown.none { it.contains("sk-test") })
        assertTrue(!sessions.exists() || sessions.list().isNullOrEmpty())
    }

    @Test
    fun aSavedMainModelWindowTooSmallForTheLoopIsReportedAsThatNotAsAnUnexpectedError() {
        val tooSmall = SettingsFixtures.verified.copy(contextTokens = MIN_CONTEXT_TOKENS - 1)
        save(
            keyless.copy(
                providers =
                    listOf(
                        SettingsFixtures.provider(
                            profile = SettingsFixtures.local,
                            models = listOf(StoredModel(SettingsFixtures.MAIN, tooSmall)),
                        ),
                    ),
            ),
        )
        assertEquals(TaskProblem.NO_MODEL, problemOfStarting())
        val broken = services.state.value as SettingsState.Broken
        assertEquals(SettingsProblem(SettingsProblemKind.MAIN_CONTEXT_TOO_SMALL, "roles.MAIN"), broken.problem)
        val shown = context.getString(settingsProblemText(broken.problem.kind))
        assertTrue(shown, shown.contains("context window"))
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val shownInChinese =
            context
                .createConfigurationContext(
                    chinese,
                ).getString(settingsProblemText(broken.problem.kind))
        assertTrue(shownInChinese, shownInChinese.contains("上下文长度"))
        assertTrue(!sessions.exists() || sessions.list().isNullOrEmpty())
    }

    @Test
    fun aMainModelWhoseKeyIsGoneAsksForTheKey() {
        save(SettingsFixtures.settings())
        assertEquals(TaskProblem.KEY_MISSING, problemOfStarting())
        assertTrue(!sessions.exists() || sessions.list().isNullOrEmpty())
    }

    @Test
    fun aTaskStartsInASessionOfItsOwnThatRecordsItsLevelAndRules() =
        runBlocking {
            save(keyless)
            val job = SupervisorJob()
            val launcher = AppTaskLauncher(context, services)
            val first = launcher.start(CoroutineScope(job), TaskOptions())
            val second = launcher.start(CoroutineScope(job), TaskOptions())

            val dirs =
                sessions
                    .listFiles()
                    .orEmpty()
                    .map { it.name }
                    .sorted()
            assertEquals(2, dirs.size)
            val log = first.session.log()
            assertEquals(TaskStarted(SecurityLevel.STANDARD, unattended = false), log.records[0].event)
            assertEquals(PolicyTuning.RULES_VERSION, (log.records[1].event as PolicyRulesRecorded).rulesVersion)
            assertNotEquals(
                log.header.sessionId,
                second.session
                    .log()
                    .header.sessionId,
            )
            assertEquals(log.header.sessionId.value, dirs.single { it == log.header.sessionId.value })

            val tap = call("call-1", "phone_tap", "screen" to "s1", "ref" to "e2")
            assertEquals(
                StepState.RUNNING,
                first.session.cards
                    .card(tap, null, started = false)
                    ?.state,
            )
            job.cancelAndJoin()
        }

    @Test
    fun aTaskForTheComputerIsUnattendedWhenAskedAndTakesNoMoreStepsThanTheProductAllows() =
        runBlocking {
            save(keyless)
            val job = SupervisorJob()
            val launcher = AppTaskLauncher(context, services)
            val limit = launcher.start(CoroutineScope(job), TaskOptions()).limit()
            val fewer = launcher.start(CoroutineScope(job), TaskOptions(unattended = true, maxSteps = limit - 1))
            val more = launcher.start(CoroutineScope(job), TaskOptions(maxSteps = limit + 1))

            assertEquals("the product's own", LoopConfig().maxStepsPerTurn, limit)
            assertEquals(limit - 1, fewer.limit())
            assertEquals("never above the product's limit", limit, more.limit())
            assertEquals(
                TaskStarted(SecurityLevel.STANDARD, unattended = true),
                fewer.session
                    .log()
                    .records[0]
                    .event,
            )
            assertEquals(
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                more.session
                    .log()
                    .records[0]
                    .event,
            )
            job.cancelAndJoin()
        }

    /** The most steps a turn of the task may take. */
    private fun StartedTask.limit(): Int = (session as AppTaskSession).setup.config.maxStepsPerTurn

    @Test
    fun aSessionsModelReadsTheImagesOfThatSessionOnly() =
        runBlocking<Unit> {
            val storage = FileStoragePort(File(context.cacheDir, "blobs-test").toPath())
            val mine = SessionFiles(storage, StoragePath("session-a"))
            val other = SessionFiles(storage, StoragePath("session-b"))
            val bytes = byteArrayOf(1, 2, 3)
            val ref = mine.blobs.put(bytes)

            assertArrayEquals(bytes, sessionBlobs(mine).bytes(ref))
            // An IOException: the adapter turns it into InvalidRequest.
            assertThrows(FileNotFoundException::class.java) { runBlocking { sessionBlobs(other).bytes(ref) } }
        }

    /** Why a snapshot of [screen] failed. */
    private suspend fun refusal(screen: ScreenPort): String? =
        try {
            screen.snapshot()
            null
        } catch (unavailable: ScreenUnavailableException) {
            unavailable.message
        }

    @Test
    fun everyTasksScreenCallsHoldTheMainDisplaysLeaseOfTheProcess() =
        runBlocking {
            save(keyless)
            val job = SupervisorJob()
            val launcher = AppTaskLauncher(context, services)
            val screens =
                List(2) {
                    val started = launcher.start(CoroutineScope(job), TaskOptions())
                    checkNotNull((started.session as AppTaskSession).setup.screen)
                }
            for (screen in screens) {
                assertEquals("the call reaches the port", "the accessibility service is not connected", refusal(screen))
            }
            assertTrue(SurfaceLeases.PROCESS.take(Display.DEFAULT_DISPLAY))
            try {
                for (screen in screens) {
                    assertEquals("display 0 is in use by another call", refusal(screen))
                }
            } finally {
                SurfaceLeases.PROCESS.give(Display.DEFAULT_DISPLAY)
            }
            job.cancelAndJoin()
        }

    @Test
    fun closingATaskClosesItsScreenPort() =
        runBlocking {
            save(keyless)
            val job = SupervisorJob()
            val started = AppTaskLauncher(context, services).start(CoroutineScope(job), TaskOptions())
            job.cancelAndJoin()
            val session = started.session as AppTaskSession
            val port = (session.setup.screen as LeasedScreen).port as AndroidScreen
            assertFalse(port.closed)

            session.close()

            assertTrue(port.closed)
        }
}
