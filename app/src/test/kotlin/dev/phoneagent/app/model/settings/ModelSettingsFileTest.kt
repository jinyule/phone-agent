package dev.phoneagent.app.model.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Reading `model-settings.json` from disk: only a file that is not there means "no settings yet". */
class ModelSettingsFileTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val stored = Json.encodeToString(serializer<ModelSettings>(), SettingsFixtures.settings())

    /** What loading finds at the settings path after [make] put something there (each in a folder of its own). */
    private fun loadAfter(make: (File) -> Unit): SettingsLoad {
        val file = File(temp.newFolder(), ModelSettingsFile.NAME)
        make(file)
        return ModelSettingsFile(file).load()
    }

    @Test
    fun theLocationReadsPathKeysOfAnyScriptAndAsciiOffsetsOnEveryPlatform() {
        val key = "名" + String(Character.toChars(0x0301)) + "x_1"
        val arabicTwelve = String(Character.toChars(0x0661)) + String(Character.toChars(0x0662))
        val found =
            listOf(
                "Unexpected JSON token at offset 12: here at path: $.$key[0].y",
                "Unexpected JSON token at offset $arabicTwelve at path: $.a",
                "nothing to locate",
            ).map { ModelSettingsFile.locate(it) }
        assertEquals(listOf("$.$key[0].y, offset 12", "$.a", null), found)
    }

    /**
     * The file [SettingsFixtures.settings] made when every provider saved its request options: written
     * by the app of that time, byte for byte, it loads as those settings today.
     */
    @Test
    fun aFileWrittenBeforeRequestOptionsCouldBeLeftOutLoadsAsItDid() {
        val old = checkNotNull(javaClass.getResource("/model-settings/written-before-anthropic.json")).readText()
        assertEquals(SettingsLoad.Loaded(SettingsFixtures.settings()), loadAfter { it.writeText(old) })
    }

    @Test
    fun aFileThatExistsButCannotBeReadIsBrokenNotMissing() {
        val unreadable = SettingsLoad.Broken(SettingsProblem(SettingsProblemKind.UNREADABLE_FILE, null))
        // Collected first, so each shape shows what it loads as.
        val loads =
            mapOf(
                "no file" to loadAfter {},
                "valid file" to loadAfter { it.writeText(stored) },
                "file without read permission" to loadAfter { SettingsFixtures.unreadable(it, stored) },
                "directory in its place" to loadAfter { SettingsFixtures.directoryAt(it) },
            )
        assertEquals(
            mapOf(
                "no file" to SettingsLoad.Empty,
                "valid file" to SettingsLoad.Loaded(SettingsFixtures.settings()),
                "file without read permission" to unreadable,
                "directory in its place" to unreadable,
            ),
            loads,
        )
    }

    @Test
    fun aResetThatCannotDeleteTheFileFailsAndKeepsIt() {
        val dir = temp.newFolder()
        val file = ModelSettingsFile(File(dir, ModelSettingsFile.NAME))
        file.save(SettingsFixtures.settings())
        check(dir.setWritable(false, false) && !dir.canWrite()) { "no write permission to take" }
        try {
            assertThrows(IOException::class.java) { file.reset() }
        } finally {
            check(dir.setWritable(true, true))
        }
        assertEquals(SettingsLoad.Loaded(SettingsFixtures.settings()), file.load())
        file.reset()
        assertEquals(SettingsLoad.Empty, file.load())
        file.reset()
    }
}
