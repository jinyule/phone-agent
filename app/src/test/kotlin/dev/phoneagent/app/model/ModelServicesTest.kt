package dev.phoneagent.app.model

import dev.phoneagent.app.model.credential.CipherUnreadable
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.Sealed
import dev.phoneagent.app.model.credential.SecretCipher
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.SettingsProblem
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.setup.AuthChoice
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SENT_ADDRESS_SHAPES
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** Loading the settings with their keys: what is shown, and what is (not) deleted. */
class ModelServicesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = SoftwareCipher()
    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val services by lazy { ModelServices(files, noBackup, cipher) }
    private val keyDir get() = File(noBackup, "credentials")

    private fun write(settings: ModelSettings) =
        File(files, ModelSettingsFile.NAME).writeText(Json.encodeToString(serializer<ModelSettings>(), settings))

    private fun reload() = runBlocking { services.reload() }

    @Test
    fun makingTheServicesGetsNeitherDirectoryUntilTheFirstLoad() {
        // Getting either directory from a Context creates it: the main thread may not (MainActivity makes these).
        val filesDir = lazy { files }
        val noBackupDir = lazy { noBackup }
        val made = ModelServices(filesDir, noBackupDir, cipher)
        made.credentials
        made.chatGptVault
        made.state.value
        assertFalse(filesDir.isInitialized())
        assertFalse(noBackupDir.isInitialized())
        runBlocking { made.reload() }
        assertTrue(filesDir.isInitialized())
        assertTrue(noBackupDir.isInitialized())
    }

    @Test
    fun theFirstLoadGetsBothDirectoriesOffTheCallingThread() {
        val caller = Thread.currentThread()
        var filesOn: Thread? = null
        var noBackupOn: Thread? = null
        val made =
            ModelServices(
                lazy { files.also { filesOn = Thread.currentThread() } },
                lazy { noBackup.also { noBackupOn = Thread.currentThread() } },
                cipher,
            )
        assertTrue(runBlocking { made.reload() } is SettingsState.Ready)
        assertNotNull(filesOn)
        assertNotNull(noBackupOn)
        assertNotSame("the files directory was got on the calling thread", caller, filesOn)
        assertNotSame("the no-backup directory was got on the calling thread", caller, noBackupOn)
    }

    @Test
    fun aKeyReadBeforeAnyLoadGetsOnlyTheNoBackupDirectoryOffTheCallingThread() {
        val caller = Thread.currentThread()
        val filesDir = lazy { files }
        var noBackupOn: Thread? = null
        val made = ModelServices(filesDir, lazy { noBackup.also { noBackupOn = Thread.currentThread() } }, cipher)
        val missing = SecretRef("api-key/custom/missing")
        val refused =
            assertThrows(ModelError.Auth::class.java) {
                runBlocking { made.credentials.secret(Credential.ApiKey(missing), rejected = null) }
            }
        assertTrue(refused.message, refused.message.orEmpty().contains("no API key is stored for $missing"))
        assertFalse(filesDir.isInitialized())
        assertNotNull(noBackupOn)
        assertNotSame("the no-backup directory was got on the calling thread", caller, noBackupOn)
    }

    @Test
    fun noFileIsNoSettingsYet() {
        assertEquals(SettingsState.Loading, services.state.value)
        assertEquals(SettingsState.Ready(null, emptyMap()), reload())
        assertEquals(SettingsState.Ready(null, emptyMap()), services.state.value)
    }

    @Test
    fun settingsWhoseKeyIsMissingAskForTheKeyInsteadOfFailingThePage() {
        // What a restore of filesDir without noBackupFilesDir (or a lost key file) looks like.
        write(SettingsFixtures.settings())
        val state = reload() as SettingsState.Ready
        assertEquals(SettingsFixtures.settings(), state.settings)
        assertEquals(mapOf(SettingsFixtures.DEEPSEEK to CredentialStatus.MISSING), state.keys)
    }

    @Test
    fun settingsWhoseKeyCannotBeDecryptedAskForTheKeyToo() {
        write(SettingsFixtures.settings())
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        assertEquals(
            mapOf(SettingsFixtures.DEEPSEEK to CredentialStatus.PRESENT),
            (reload() as SettingsState.Ready).keys,
        )
        // A restore onto another device, or a cleared Keystore.
        cipher.forget()
        assertEquals(
            mapOf(SettingsFixtures.DEEPSEEK to CredentialStatus.UNREADABLE),
            (reload() as SettingsState.Ready).keys,
        )
    }

    @Test
    fun aBrokenFileDeletesNoKeyUntilTheUserResets() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        services.credentials.put(SecretRef("api-key/other/1"), "sk-test-other-not-a-real-key")
        File(files, ModelSettingsFile.NAME).writeText("{ not json")
        val broken = reload() as SettingsState.Broken
        assertEquals(SettingsProblemKind.MALFORMED, broken.problem.kind)
        assertEquals(2, keyDir.listFiles()!!.size)
        assertEquals(2, (reload() as SettingsState.Broken).let { keyDir.listFiles()!!.size })

        assertEquals(ResetResult(SettingsState.Ready(null, emptyMap()), emptySet()), runBlocking { services.reset() })
        assertEquals(emptyList<File>(), keyDir.listFiles()!!.toList())
        assertTrue(!File(files, ModelSettingsFile.NAME).exists())
    }

    @Test
    fun aResetSaysWhatItCouldNotDeleteAndALaterResetDeletesIt() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        services.credentials.put(SecretRef("api-key/other/1"), "sk-test-other-not-a-real-key")
        val settingsFile = File(files, ModelSettingsFile.NAME)
        settingsFile.writeText("{ not json")
        reload() as SettingsState.Broken

        /** What a reset reports, and how many keys are left after it. */
        fun reset(): List<Any> {
            val reset = runBlocking { services.reset() }
            return listOf(reset.state.javaClass.simpleName, reset.left, keyDir.listFiles()!!.size)
        }

        /** A reset while [dir] cannot be written. */
        fun resetWithout(dir: File): List<Any> {
            val path = dir.toPath()
            val writable = Files.getPosixFilePermissions(path)
            Files.setPosixFilePermissions(path, writable.filterNot { it.name.endsWith("_WRITE") }.toSet())
            return try {
                reset()
            } finally {
                Files.setPosixFilePermissions(path, writable)
            }
        }
        val seen = listOf(resetWithout(files), resetWithout(keyDir), reset())
        assertEquals(
            listOf(
                listOf("Broken", setOf(ResetLeftover.SETTINGS), 2),
                listOf("Ready", setOf(ResetLeftover.KEYS), 2),
                listOf("Ready", emptySet<ResetLeftover>(), 0),
            ),
            seen,
        )
        assertFalse(settingsFile.exists())
    }

    /** [services]' reset while [dir] keeps only the permissions [kept] allows. */
    private fun resetWhile(
        dir: File,
        kept: (PosixFilePermission) -> Boolean,
    ): ResetResult {
        val path = dir.toPath()
        val before = Files.getPosixFilePermissions(path)
        Files.setPosixFilePermissions(path, before.filter(kept).toSet())
        return try {
            runBlocking { services.reset() }
        } finally {
            Files.setPosixFilePermissions(path, before)
        }
    }

    @Test
    fun aResetThatCannotDeleteUsableSettingsLoadsThemAndDeletesOnlyTheKeysTheyDoNotUse() {
        val used = SecretRef("api-key/custom/saved")
        val unused = SecretRef("api-key/other/1")
        val settings = gatewaySettings(used)
        write(settings)
        services.credentials.put(used, KEY)
        services.credentials.put(unused, "sk-test-other-not-a-real-key")
        // Not loaded before: the state it reports is one it loaded itself.
        val reset = resetWhile(files) { !it.name.endsWith("_WRITE") }
        val ready = SettingsState.Ready(settings, mapOf(SettingsFixtures.gateway.id to CredentialStatus.PRESENT))
        assertEquals(
            listOf<Any>(
                ResetResult(ready, setOf(ResetLeftover.SETTINGS)),
                ready,
                CredentialStatus.PRESENT,
                CredentialStatus.MISSING,
            ),
            listOf(reset, services.state.value, services.credentials.status(used), services.credentials.status(unused)),
        )
        assertTrue(File(files, ModelSettingsFile.NAME).exists())
    }

    @Test
    fun aResetThatCanDeleteNeitherUsableSettingsNorAKeyTheyDoNotUseSaysBothAreLeft() {
        val used = SecretRef("api-key/custom/saved")
        val settings = gatewaySettings(used)
        write(settings)
        services.credentials.put(used, KEY)
        services.credentials.put(SecretRef("api-key/other/1"), "sk-test-other-not-a-real-key")
        val keys = keyDir.toPath()
        val writable = Files.getPosixFilePermissions(keys)
        Files.setPosixFilePermissions(keys, writable.filterNot { it.name.endsWith("_WRITE") }.toSet())
        val reset =
            try {
                resetWhile(files) { !it.name.endsWith("_WRITE") }
            } finally {
                Files.setPosixFilePermissions(keys, writable)
            }
        val ready = SettingsState.Ready(settings, mapOf(SettingsFixtures.gateway.id to CredentialStatus.PRESENT))
        assertEquals(
            listOf<Any>(ResetResult(ready, setOf(ResetLeftover.SETTINGS, ResetLeftover.KEYS)), 2),
            listOf(reset, keyDir.listFiles()!!.size),
        )
    }

    @Test
    fun aResetThatCannotDeleteBrokenSettingsShowsThemBrokenAndDeletesNoKey() {
        services.credentials.put(SettingsFixtures.REF, KEY)
        services.credentials.put(SecretRef("api-key/other/1"), "sk-test-other-not-a-real-key")
        File(files, ModelSettingsFile.NAME).writeText("{ not json")
        val reset = resetWhile(files) { !it.name.endsWith("_WRITE") }
        assertEquals(
            listOf<Any?>(SettingsProblemKind.MALFORMED, setOf(ResetLeftover.SETTINGS), 2),
            listOf((reset.state as? SettingsState.Broken)?.problem?.kind, reset.left, keyDir.listFiles()!!.size),
        )
    }

    /** Gateway settings whose key is [ref], with [main] as the only model, on [profile]. */
    private fun gatewaySettings(
        ref: SecretRef,
        main: ModelId = ModelId("gateway-main"),
        profile: ProviderProfile = SettingsFixtures.gateway,
    ): ModelSettings {
        val keyed = profile.copy(credential = Credential.ApiKey(ref))
        return SettingsFixtures.anthropic(
            profile = keyed,
            models = listOf(StoredModel(main, SettingsFixtures.verified.copy(contextTokens = 200_000))),
            roles = mapOf(ModelRole.MAIN to RoleBinding(keyed.id, main)),
        )
    }

    @Test
    fun savedSettingsWithTheKeyInAModelNameTheAddressOrAHeaderAreBrokenAndKeepTheirKeys() {
        val ref = SecretRef("api-key/custom/saved")
        val gateway = SettingsFixtures.gateway
        val files =
            mapOf(
                "model" to gatewaySettings(ref, main = ModelId("model-$KEY")),
                "address" to gatewaySettings(ref, profile = gateway.copy(baseUrl = "${gateway.baseUrl}/$KEY")),
                "header" to gatewaySettings(ref, profile = gateway.copy(headers = mapOf("X-Team" to "team-$KEY"))),
            )
        services.credentials.put(ref, KEY)
        services.credentials.put(SecretRef("api-key/other/1"), "sk-test-other-not-a-real-key")
        val seen =
            files.mapValues { (_, settings) ->
                write(settings)
                listOf(reload(), keyDir.listFiles()!!.size)
            }
        val broken = SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, "providers[0]"))
        assertEquals(files.mapValues { listOf(broken, 2) }, seen)
        write(gatewaySettings(ref))
        assertEquals(
            SettingsState.Ready(gatewaySettings(ref), mapOf(gateway.id to CredentialStatus.PRESENT)),
            reload(),
        )
    }

    @Test
    fun aStoredKeyIsComparedAsItIsSentWithoutTheSpaceAroundIt() {
        val ref = SecretRef("api-key/custom/saved")
        val gateway = SettingsFixtures.gateway
        val files =
            mapOf(
                "model" to gatewaySettings(ref, main = ModelId("model-$KEY")),
                "address" to gatewaySettings(ref, profile = gateway.copy(baseUrl = "${gateway.baseUrl}/$KEY")),
                "header" to gatewaySettings(ref, profile = gateway.copy(headers = mapOf("X-Team" to "team-$KEY"))),
            )
        services.credentials.put(ref, "  $KEY ")
        val seen =
            files.mapValues { (_, settings) ->
                write(settings)
                reload()
            }
        val broken = SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, "providers[0]"))
        assertEquals(files.mapValues { broken }, seen)
    }

    @Test
    fun aStoredKeyOfOnlySpaceIsInNoFieldEvenWhereThatSpaceIsWritten() {
        val ref = SecretRef("api-key/custom/saved")
        val gateway = SettingsFixtures.gateway
        val settings = gatewaySettings(ref, profile = gateway.copy(headers = mapOf("X-Team" to "team   blue")))
        write(settings)
        services.credentials.put(ref, "   ")
        assertEquals(SettingsState.Ready(settings, mapOf(gateway.id to CredentialStatus.PRESENT)), reload())
    }

    @Test
    fun brokenSettingsPointAtTheProviderByItsPlaceNotByAnIdThatHoldsTheKey() {
        val ref = SecretRef("api-key/custom/saved")
        val gateway = SettingsFixtures.gateway
        val named = gatewaySettings(ref, main = ModelId("model-$KEY"), profile = gateway.copy(id = ProviderId(KEY)))
        val before = gatewaySettings(SecretRef("api-key/first/saved"), profile = gateway.copy(id = ProviderId("first")))
        write(named.copy(providers = before.providers + named.providers))
        services.credentials.put(ref, KEY)
        val broken = SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, "providers[1]"))
        assertEquals(broken, reload())
    }

    @Test
    fun aKeyReadOnceForALoadIsNotShownUsableWhenThatReadFailed() {
        val ref = SecretRef("api-key/custom/saved")
        var opens = 0
        val firstFails =
            object : SecretCipher by cipher {
                override fun open(
                    sealed: Sealed,
                    aad: ByteArray,
                ): ByteArray {
                    opens++
                    if (opens == 1) throw CipherUnreadable(null, permanent = false)
                    return cipher.open(sealed, aad)
                }
            }
        val flaky = ModelServices(files, noBackup, firstFails)
        val settings = gatewaySettings(ref, main = ModelId("model-$KEY"))
        write(settings)
        flaky.credentials.put(ref, KEY)
        val seen = listOf(runBlocking { flaky.reload() }, runBlocking { flaky.reload() })
        assertEquals(
            listOf(
                SettingsState.Ready(settings, mapOf(SettingsFixtures.gateway.id to CredentialStatus.UNREADABLE)),
                SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, "providers[0]")),
            ),
            seen,
        )
        assertEquals(2, opens)
    }

    @Test
    fun savedSettingsWithTheKeyInTheAddressTheHttpClientSendsAreBroken() {
        val ref = SecretRef("api-key/custom/saved")
        val seen =
            SENT_ADDRESS_SHAPES.mapValues { (_, shape) ->
                write(gatewaySettings(ref, profile = SettingsFixtures.gateway.copy(baseUrl = shape.baseUrl)))
                services.credentials.put(ref, shape.key)
                reload()
            }
        val broken = SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, "providers[0]"))
        assertEquals(SENT_ADDRESS_SHAPES.mapValues { broken }, seen)
    }

    @Test
    fun aKeyThatCannotBeReadIsNotComparedAndOnlyAskedForAgain() {
        val ref = SecretRef("api-key/custom/saved")
        val settings = gatewaySettings(ref, main = ModelId("model-$KEY"))
        write(settings)
        services.credentials.put(ref, KEY)
        cipher.forget()
        assertEquals(
            SettingsState.Ready(settings, mapOf(SettingsFixtures.gateway.id to CredentialStatus.UNREADABLE)),
            reload(),
        )
    }

    @Test
    fun aResetThatCannotListTheKeysSaysKeysAreLeft() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        services.credentials.put(SecretRef("api-key/other/1"), "sk-test-other-not-a-real-key")
        File(files, ModelSettingsFile.NAME).writeText("{ not json")
        reload() as SettingsState.Broken
        val path = keyDir.toPath()
        val readable = Files.getPosixFilePermissions(path)
        // Writable and searchable, so each key could be deleted, but the directory cannot be listed.
        Files.setPosixFilePermissions(path, readable.filterNot { it.name.endsWith("_READ") }.toSet())
        val reset =
            try {
                runBlocking { services.reset() }
            } finally {
                Files.setPosixFilePermissions(path, readable)
            }
        assertEquals(
            listOf<Any>("Ready", setOf(ResetLeftover.KEYS), 2),
            listOf(reset.state.javaClass.simpleName, reset.left, keyDir.listFiles()!!.size),
        )
        assertEquals(ResetResult(SettingsState.Ready(null, emptyMap()), emptySet()), runBlocking { services.reset() })
        assertEquals(emptyList<File>(), keyDir.listFiles()!!.toList())
    }

    @Test
    fun aResetThatCannotReachTheKeysDirectorySaysKeysAreLeft() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        File(files, ModelSettingsFile.NAME).writeText("{ not json")
        reload() as SettingsState.Broken
        val parent = noBackup.toPath()
        val searchable = Files.getPosixFilePermissions(parent)
        // The keys' directory is there and readable, but its parent cannot be searched to reach it.
        Files.setPosixFilePermissions(parent, searchable.filterNot { it.name.endsWith("_EXECUTE") }.toSet())
        val reset =
            try {
                runBlocking { services.reset() }
            } finally {
                Files.setPosixFilePermissions(parent, searchable)
            }
        assertEquals(
            listOf<Any>("Ready", setOf(ResetLeftover.KEYS), 1),
            listOf(reset.state.javaClass.simpleName, reset.left, keyDir.listFiles()!!.size),
        )
    }

    @Test
    fun aResetThatCanListButNotDeleteTheKeysSaysKeysAreLeft() {
        services.credentials.put(SettingsFixtures.REF, KEY)
        File(files, ModelSettingsFile.NAME).writeText("{ not json")
        reload() as SettingsState.Broken
        // Listed, but neither written nor searched: no key in it can be deleted, or even looked up.
        val reset = resetWhile(keyDir) { it == PosixFilePermission.OWNER_READ }
        assertEquals(
            listOf<Any>("Ready", setOf(ResetLeftover.KEYS), 1),
            listOf(reset.state.javaClass.simpleName, reset.left, keyDir.listFiles()!!.size),
        )
        assertEquals(ResetResult(SettingsState.Ready(null, emptyMap()), emptySet()), runBlocking { services.reset() })
        assertEquals(emptyList<File>(), keyDir.listFiles()!!.toList())
    }

    @Test
    fun aBrokenFileIsNotOverwrittenBySavingUntilTheUserResets() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        val file = File(files, ModelSettingsFile.NAME)
        file.writeText("{ not json")
        reload() as SettingsState.Broken
        FakeProvider().use { provider ->
            val custom = ProviderForm.start(null)
            val form = custom.copy(baseUrl = provider.baseUrl, auth = AuthChoice.NONE, mainModel = "main-model")
            val outcome = runBlocking { services.testAndSave(form) }
            // Collected first, so a run that saves shows everything it changed.
            assertEquals(
                listOf<Any>(SetupOutcome.SettingsBroken, "{ not json", CredentialStatus.PRESENT, 0),
                listOf(
                    outcome,
                    file.readText(),
                    services.credentials.status(SettingsFixtures.REF),
                    provider.requests.size,
                ),
            )
            runBlocking { services.reset() }
            assertTrue(runBlocking { services.testAndSave(form) } is SetupOutcome.Saved)
        }
    }

    @Test
    fun aSaveBeforeAnyLoadFindsTheBrokenFileFirst() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        val file = File(files, ModelSettingsFile.NAME)
        file.writeText("{ not json")
        FakeProvider().use { provider ->
            val custom = ProviderForm.start(null)
            val form = custom.copy(baseUrl = provider.baseUrl, auth = AuthChoice.NONE, mainModel = "main-model")
            val outcome = runBlocking { services.testAndSave(form) }
            assertEquals(
                listOf<Any>(SetupOutcome.SettingsBroken, "{ not json", CredentialStatus.PRESENT, 0),
                listOf(
                    outcome,
                    file.readText(),
                    services.credentials.status(SettingsFixtures.REF),
                    provider.requests.size,
                ),
            )
            assertTrue(services.state.value is SettingsState.Broken)
        }
    }

    /**
     * A key and the settings that use it, then [make] spoils the settings file; then a save, after a
     * reload or as the first thing; then a reset. What the services show and keep at each step.
     */
    private fun saveOverSpoiledFile(
        make: (File) -> Unit,
        reloadFirst: Boolean,
        provider: FakeProvider,
    ): List<Any> {
        val root = temp.newFolder()
        val services =
            ModelServices(File(root, "files").also { it.mkdir() }, File(root, "no_backup").also { it.mkdir() }, cipher)
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        make(File(root, "files/${ModelSettingsFile.NAME}"))
        val custom = ProviderForm.start(null)
        val form = custom.copy(baseUrl = provider.baseUrl, auth = AuthChoice.NONE, mainModel = "main-model")
        val sentBefore = provider.requests.size
        val outcome =
            runBlocking {
                if (reloadFirst) services.reload()
                services.testAndSave(form)
            }
        val spoiled =
            listOf(
                services.state.value,
                outcome,
                services.credentials.status(SettingsFixtures.REF),
                provider.requests.size - sentBefore,
            )
        val reset = runBlocking { services.reset() }.state
        return spoiled + listOf(reset, services.credentials.status(SettingsFixtures.REF))
    }

    @Test
    fun aSettingsFileThatCannotBeReadKeepsItsKeysAndRefusesSavesUntilTheUserResets() {
        val stored = Json.encodeToString(serializer<ModelSettings>(), SettingsFixtures.settings())
        val shapes =
            mapOf<String, (File) -> Unit>(
                "file without read permission" to { SettingsFixtures.unreadable(it, stored) },
                "directory in its place" to { SettingsFixtures.directoryAt(it) },
            )
        // Collected first, so each cell shows everything a run that ignores the spoiled file changes.
        val seen =
            FakeProvider().use { provider ->
                shapes.entries
                    .flatMap { (shape, make) ->
                        listOf(true, false).map { reloadFirst ->
                            val cell = "$shape, ${if (reloadFirst) "reload" else "save"} first"
                            cell to saveOverSpoiledFile(make, reloadFirst, provider)
                        }
                    }.toMap()
            }
        val broken = SettingsState.Broken(SettingsProblem(SettingsProblemKind.UNREADABLE_FILE, null))
        assertEquals(4, seen.size)
        assertEquals(
            seen.keys.associateWith {
                listOf(
                    broken,
                    SetupOutcome.SettingsBroken,
                    CredentialStatus.PRESENT,
                    0,
                    SettingsState.Ready(null, emptyMap()),
                    CredentialStatus.MISSING,
                )
            },
            seen,
        )
    }

    @Test
    fun aMissingFileIsNoSettingsAndTheKeysNobodyUsesGo() {
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        assertEquals(
            listOf(SettingsState.Ready(null, emptyMap()), CredentialStatus.MISSING),
            listOf(reload(), services.credentials.status(SettingsFixtures.REF)),
        )
    }

    @Test
    fun aSuccessfulLoadDeletesKeysNoProviderUses() {
        write(SettingsFixtures.settings())
        services.credentials.put(SettingsFixtures.REF, "sk-test-not-a-real-key")
        val orphan = SecretRef("api-key/deepseek/ffffffff")
        services.credentials.put(orphan, "sk-test-orphan-not-a-real-key")
        reload()
        assertEquals(CredentialStatus.PRESENT, services.credentials.status(SettingsFixtures.REF))
        assertEquals(CredentialStatus.MISSING, services.credentials.status(orphan))
    }
}

private const val KEY = "sk-test-not-a-real-key"
