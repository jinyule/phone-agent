package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DeviceProfileTest {
    private fun load(
        yaml: String,
        fileName: String = "test-device.yaml",
    ): DeviceProfile = DeviceProfile.load("d.yaml", fileName, yaml)

    private fun problems(
        yaml: String,
        fileName: String = "test-device.yaml",
    ): List<String> =
        assertThrows<InvalidEvalFilesException> { load(yaml, fileName) }.problems.map { it.message.orEmpty() }

    private fun sample(
        old: String,
        new: String,
    ): String {
        check(old in SAMPLE) { old }
        return SAMPLE.replace(old, new)
    }

    @Test
    fun theSampleLoads() {
        val device = load(SAMPLE)
        assertEquals(TEST_DEVICE, device)
        assertEquals("com.android.chrome", device.packageOf("browser"))
    }

    @Test
    fun theIdIsTheFileName() {
        assertEquals(
            listOf("d.yaml:1:5: id: 'test-device' differs from the file name other.yaml"),
            problems(SAMPLE, "other.yaml"),
        )
        assertEquals(
            listOf("d.yaml:1:5: id: 'Test_Device' is not a profile id ([a-z0-9-]{3,64})"),
            problems(sample("id: test-device", "id: Test_Device"), "Test_Device.yaml"),
        )
    }

    @Test
    fun theSdkIsInRange() {
        load(sample("sdk: 36", "sdk: 30"))
        load(sample("sdk: 36", "sdk: 40"))
        assertEquals(listOf("d.yaml:2:6: sdk: 29 is not in 30..40"), problems(sample("sdk: 36", "sdk: 29")))
        assertEquals(listOf("d.yaml:2:6: sdk: 41 is not in 30..40"), problems(sample("sdk: 36", "sdk: 41")))
    }

    @Test
    fun theLocaleIsALanguageAndARegion() {
        load(sample("locale: en-US", "locale: zh-CN"))
        assertEquals(
            listOf("d.yaml:3:9: locale: 'en_US' is not a locale ([a-z]{2}-[A-Z]{2})"),
            problems(sample("locale: en-US", "locale: en_US")),
        )
    }

    @Test
    fun rolesArePackages() {
        assertEquals(listOf("d.yaml:4:7: apps: needs at least one role"), problems(sample(APPS, "apps: {}")))
        assertEquals(
            listOf("d.yaml:5:13: apps.settings: 'settings' is not a package name"),
            problems(sample("settings: com.android.settings", "settings: settings")),
        )
        assertEquals(
            listOf("d.yaml:5:6: apps.X: 'X' is not a role ([a-z]{2,32})"),
            problems(sample("settings: com.android.settings", "X: com.android.settings")),
        )
    }

    @Test
    fun aHostilePackageNameFailsAtItsPosition() {
        val long = "a.".repeat(12_000) + "b"
        assertEquals(
            listOf("d.yaml:5:13: apps.settings: '$long' is not a package name"),
            problems(sample("settings: com.android.settings", "settings: $long")),
        )
    }

    @Test
    fun aPackageNameIsBoundedBeforeItsSegmentsAreRead() {
        val sixteen = List(16) { "a" }.joinToString(".")
        val longest = "a." + "b".repeat(253)
        val expected =
            mapOf(
                "com.android.chrome" to true,
                "a.b_9" to true,
                sixteen to true,
                "$sixteen.a" to false,
                longest to true,
                longest + "c" to false,
                "chrome" to false,
                "a..b" to false,
                ".a.b" to false,
                "a.b." to false,
                "1a.b" to false,
                "a.b-c" to false,
            )
        assertEquals(expected, expected.keys.associateWith(::isPackageName))
    }

    @Test
    fun noRoleIsThisApp() {
        for (pkg in listOf("dev.phoneagent", "dev.phoneagent.debug")) {
            assertEquals(
                listOf("d.yaml:5:13: apps.settings: '$pkg' is this app; tasks never drive it"),
                problems(sample("settings: com.android.settings", "settings: $pkg")),
            )
        }
        load(sample("settings: com.android.settings", "settings: dev.phoneagentx"))
    }

    @Test
    fun twoRolesHaveTwoPackages() {
        assertEquals(
            listOf("d.yaml:5:3: apps: two roles have the same package"),
            problems(sample("files: com.google.android.documentsui", "files: com.android.settings")),
        )
    }

    @Test
    fun theLauncherIsAPackage() {
        assertEquals(
            listOf("d.yaml:10:11: launcher: 'launcher' is not a package name"),
            problems(sample("launcher: com.google.android.apps.nexuslauncher", "launcher: launcher")),
        )
    }

    @Test
    fun theOtherPartsOfAnAppAreKnownRolesPackages() {
        val search = "com.google.android.settings.intelligence"
        assertEquals(mapOf("settings" to listOf(search)), load(SAMPLE + "parts: {settings: [$search]}\n").parts)
        assertEquals(
            listOf(
                "d.yaml:11:34: parts.settings[1]: 'dev.phoneagent' is this app; tasks never drive it",
                "d.yaml:11:57: parts.mail: 'mail' is not a role of this profile",
            ),
            problems(SAMPLE + "parts: {settings: [com.a.search, dev.phoneagent], mail: [com.a.mail]}\n"),
        )
    }
}

private val APPS =
    """
    apps:
      settings: com.android.settings
      contacts: com.google.android.contacts
      clock: com.google.android.deskclock
      files: com.google.android.documentsui
      browser: com.android.chrome
    """.trimIndent()

private val SAMPLE = "id: test-device\nsdk: 36\nlocale: en-US\n$APPS\nlauncher: com.google.android.apps.nexuslauncher\n"
