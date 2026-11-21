package dev.phoneagent.app.helper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.R
import dev.phoneagent.privileged.handoff.HandoffContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The start script written for phones without wireless debugging: what it may do with the nonce,
 * what it must not hold, and where it is written. Whether it starts a helper is checked on a device.
 */
@RunWith(RobolectricTestRunner::class)
class UsbStartScriptTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val template =
        context.resources.openRawResource(R.raw.start_helper).use { it.readBytes().toString(Charsets.UTF_8) }

    /** The template filled in for another package, so every name the app fills in can be told apart. */
    private val rendered = UsbStartScript.render(template, OTHER_PACKAGE)

    @Test
    fun theNonceIsOnlyEverAnArgumentOfTheBuiltinEchoPipedIntoAProgram() {
        assertEquals(emptyList<String>(), nonceViolations(rendered))
        assertEquals("the hash and the helper's stdin", 2, nonceUses(rendered).size)
    }

    @Test
    fun theCheckRejectsEveryOtherUseOfTheNonce() {
        val bad =
            listOf(
                "hash=\$(printf '%s' \"\$nonce\" | sha256sum)",
                "echo \"\$nonce\" > /sdcard/nonce",
                "echo \"\${nonce}\"",
                "echo \"\$nonce\" || true",
                "x=\$(echo \"\$nonce\")",
                "app_process \"\$nonce\" | cat",
                "true; cat \"\$nonce\" | sha256sum",
            )
        for (line in bad) {
            assertEquals(line, 1, nonceViolations(line).size)
        }
    }

    @Test
    fun theNonceIsMadeOnceAndNeverTraced() {
        val commands = commands(rendered)
        assertEquals(1, commands.count { NONCE_ASSIGNED.containsMatchIn(it) })
        assertEquals(emptyList<String>(), commands.filter { TRACING.containsMatchIn(it) })
        assertFalse("printf may be another program in mksh", "printf" in rendered)
    }

    @Test
    fun theScriptHoldsNoSecretAndNoInstallPath() {
        assertEquals(null, HEX_64.find(rendered)?.value)
        assertFalse("the APK path changes on every update; the script asks pm", "/data/" in rendered)
        assertTrue("pm path \"\$pkg\"" in rendered)
        assertTrue("CLASSPATH=\"\$apk\"" in rendered)
        assertTrue("ASCII only", template.all { it.code < ASCII_END })
    }

    @Test
    fun everyNameComesFromTheAppAndItsContract() {
        assertFalse("a placeholder was left", '@' in rendered)
        assertTrue("pkg='$OTHER_PACKAGE'" in rendered)
        assertTrue("authority='content://${HandoffContract.authority(OTHER_PACKAGE)}'" in rendered)
        assertTrue("name='${HandoffContract.processName(OTHER_PACKAGE)}'" in rendered)
        assertTrue("main='${HandoffContract.HELPER_MAIN_CLASS}'" in rendered)
        assertFalse(
            "only the helper's class names this app",
            "dev.phoneagent" in rendered.replace(HandoffContract.HELPER_MAIN_CLASS, ""),
        )
        for (word in listOf(
            "--method ${HandoffContract.METHOD_ARM}",
            "--method ${HandoffContract.METHOD_STATUS}",
            "${HandoffContract.KEY_ACCEPTED}=true",
            "${HandoffContract.KEY_STATE}=CONNECTED",
            "${HandoffContract.KEY_HELPER_PID}=",
        )) {
            assertTrue(word, word in rendered)
        }
    }

    @Test
    fun theScriptIsWrittenToTheAppsExternalFilesAndReplacesTheOldOne() {
        val script = UsbStartScript(context)
        val written = checkNotNull(script.write()) { "no external files directory" }
        assertEquals(context.getExternalFilesDir(null), written.parentFile)
        assertEquals(UsbStartScript.FILE_NAME, written.name)
        assertEquals(UsbStartScript.render(template, context.packageName), written.readText())

        written.writeText("an older script")
        assertEquals(written, script.write())

        assertEquals(script.render(), written.readText())
        assertEquals("nothing else is left behind", listOf(written), written.parentFile?.listFiles()?.toList())
        assertEquals("adb shell sh ${written.absolutePath}", UsbStartScript.command(written))
    }

    private companion object {
        const val OTHER_PACKAGE = "org.example.agent"
        const val ASCII_END = 128

        /** Reads the nonce's value: `$nonce` or `${nonce}`, not its length `${#nonce}`. */
        val NONCE_READ = Regex("""\$\{?nonce\b""")
        val NONCE_ASSIGNED = Regex("""(^|[\s;(])nonce=""")
        val TRACING = Regex("""\bset\s+(-\w*[xv]|-o\s+(xtrace|verbose))""")
        val HEX_64 = Regex("[0-9a-fA-F]{64}")

        /** Where one simple command of a pipeline or list starts or ends. */
        val COMMAND_BOUNDARY = charArrayOf('|', ';', '&', '(', ')', '`')

        /** The script's commands: comment lines dropped, continued lines joined. */
        fun commands(script: String): List<String> =
            script
                .replace("\\\n", " ")
                .lines()
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }

        /** Each simple command that reads the nonce, and the two characters after it. */
        fun nonceUses(script: String): List<Pair<String, String>> =
            commands(script).flatMap { line ->
                NONCE_READ
                    .findAll(line)
                    .map { read ->
                        val start = line.lastIndexOfAny(COMMAND_BOUNDARY, read.range.first) + 1
                        val end = line.indexOfAny(COMMAND_BOUNDARY, read.range.last).takeIf { it >= 0 } ?: line.length
                        line.substring(start, end).trim() to line.substring(end).take(2)
                    }.toList()
            }

        /**
         * The uses of the nonce that may put it where other processes can read it: anything but the
         * builtin `echo`, without redirection, piped (`|`, not `||`) into the next program.
         */
        fun nonceViolations(script: String): List<String> =
            nonceUses(script)
                .filterNot { (command, after) ->
                    command.split(' ').first() == "echo" &&
                        '>' !in command &&
                        '<' !in command &&
                        after.startsWith('|') &&
                        !after.startsWith("||")
                }.map { it.first }
    }
}
