package dev.phoneagent.app.model

import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.attribute.PosixFilePermission

/**
 * What a reset that could not delete everything does to the keys open tasks hold: one that kept
 * the settings keeps the holds too, so a later save leaves a held key alone; one that deleted the
 * settings drops every hold, so a key it could not delete goes with the next load.
 */
class ModelServicesResetHoldTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val services by lazy { ModelServices(files, noBackup, SoftwareCipher()) }
    private val keyDir get() = File(noBackup, "credentials")

    @Test
    fun aResetThatKeptTheSettingsKeepsAnOpenTasksHoldThroughTheNextSave() {
        FakeProvider().use { provider ->
            val form =
                ProviderForm
                    .start(
                        null,
                    ).copy(baseUrl = provider.baseUrl, apiKey = OLD_KEY, mainModel = "main-model")
            val old = refOf(runBlocking { services.testAndSave(form) })
            val held = checkNotNull(runBlocking { services.takeTaskSettings() }?.key)
            val reset = services.resetWhile(files) { !it.name.endsWith("_WRITE") }
            val saved = refOf(runBlocking { services.testAndSave(form.copy(apiKey = NEW_KEY)) })
            val seen = listOf(reset.left, services.credentials.status(old), services.credentials.status(saved))
            runBlocking { held.release() }
            assertEquals(
                "the task keeps its key until it lets go of it",
                listOf(setOf(ResetLeftover.SETTINGS), CredentialStatus.PRESENT, CredentialStatus.PRESENT),
                seen,
            )
            assertEquals(CredentialStatus.MISSING, services.credentials.status(old))
        }
    }

    @Test
    fun aResetThatDeletedTheSettingsButNotAHeldKeyLeavesItToTheNextLoad() {
        val ref = SettingsFixtures.REF
        File(files, ModelSettingsFile.NAME)
            .writeText(Json.encodeToString(serializer<ModelSettings>(), SettingsFixtures.settings()))
        services.credentials.put(ref, OLD_KEY)
        runBlocking { services.reload() }
        val held = checkNotNull(runBlocking { services.takeTaskSettings() }?.key)
        // Listed, but neither written nor searched: no key in it can be deleted.
        val reset = services.resetWhile(keyDir) { it == PosixFilePermission.OWNER_READ }
        val left = keyDir.listFiles()!!.size
        runBlocking { services.reload() }
        val seen = listOf(reset.left, left, services.credentials.status(ref))
        runBlocking { held.release() }
        assertEquals(
            "a hold from before the reset keeps nothing",
            listOf(setOf(ResetLeftover.KEYS), 1, CredentialStatus.MISSING),
            seen,
        )
    }

    private fun refOf(outcome: SetupOutcome): SecretRef = (outcome as SetupOutcome.Saved).settings.refs().single()

    private companion object {
        const val OLD_KEY = "sk-test-old-not-a-real-key"
        const val NEW_KEY = "sk-test-new-not-a-real-key"
    }
}
