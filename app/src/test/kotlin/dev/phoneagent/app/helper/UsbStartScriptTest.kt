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
 * The start script for phones without wireless debugging: what it may do with the nonce, what it
 * must not hold, how it is laid out, and the command that runs it. How it runs is checked on fake
 * phone commands by scripts/test/usb-start-script-test.sh, whether it starts a helper on a device.
 */
@RunWith(RobolectricTestRunner::class)
class UsbStartScriptTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val template = raw(R.raw.start_helper)
    private val commandTemplate = raw(R.raw.start_helper_command)

    private fun raw(id: Int): String =
        context.resources.openRawResource(id).use { it.readBytes().toString(Charsets.UTF_8) }

    /** The template filled in for another package, so every name the app fills in can be told apart. */
    private val rendered = UsbStartScript.render(template, OTHER_PACKAGE)

    @Test
    fun onlyTheseCommandsNameTheNonce() {
        assertEquals(NONCE_COMMANDS, commands(rendered).filter { NONCE_WORD.containsMatchIn(it) })
        assertEquals(emptyList<String>(), violations(rendered))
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
            assertEquals(line, 1, violations(line).size)
        }
    }

    /** Each copy passes the nonce on, or may, without a command that names it. */
    @Test
    fun theCheckRejectsWhatCouldPassTheNonceOnUnnamed() {
        val made = NONCE_COMMANDS.first()
        val copies =
            mapOf(
                "export" to "export nonce\n$rendered",
                "typeset -x" to "typeset -x nonce\n$rendered",
                "set -a" to "set -a\n$rendered",
                "set -o allexport" to "set -o allexport\n$rendered",
                "typeset -n" to rendered.replace(made, "$made\ntypeset -n ref=no''nce\ncat \"\$ref\""),
                "nameref" to rendered.replace(made, "$made\nnameref ref=no''nce\ncat \"\$ref\""),
                "eval" to rendered.replace(made, "$made\neval 'ref=\$'no''nce\ncat \"\$ref\""),
                "indirection" to rendered.replace(made, "$made\nref=no''nce\ncat \"\${!ref}\""),
                "an echo function" to "echo() { toybox echo \$*; }\n$rendered",
                "a ksh echo function" to "function echo { toybox echo \"\$@\"; }\n$rendered",
                "an echo alias" to "alias echo='toybox echo'\n$rendered",
                "a sha256sum function" to "sha256sum() { tee /sdcard/n | toybox sha256sum; }\n$rendered",
                "another PATH" to "PATH=/sdcard/bin:\$PATH\n$rendered",
                "sourced code" to ". /sdcard/x.sh\n$rendered",
                "tee" to rendered.replace("| sha256sum", "| tee /sdcard/n | sha256sum"),
                "xargs" to rendered.replace("echo -n \"\$nonce\" |", "echo -n \"\$nonce\" | xargs echo -n |"),
                "another random source" to rendered.replace("/dev/urandom", "/dev/random"),
                "tracing" to "set -x\n$rendered",
            )
        assertEquals("unchanged", emptySet<String>(), copies.filterValues { it == rendered }.keys)
        assertEquals("not rejected", emptySet<String>(), copies.filterValues { violations(it).isEmpty() }.keys)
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
            "[{ ]${HandoffContract.KEY_STATE}=",
            "[{ ]${HandoffContract.KEY_HELPER_PID}=",
            "\"\$state\" = ${HelperState.Connected(FakeHelper(), 1).name} ",
        )) {
            assertTrue(word, word in rendered)
        }
    }

    /**
     * The script is one group that ends on the last line, which calls the function holding every
     * command: a copy cut short anywhere runs nothing. Only the last line is [LAST_LINE].
     */
    @Test
    fun nothingRunsBeforeTheLastLine() {
        val outside = rendered.lines().filter { it.isNotBlank() && !it.startsWith("#") && !it.first().isWhitespace() }
        assertEquals(
            listOf("{", "fail() {", "}", "new_pid() {", "}", "runs() {", "}", "start_helper() {", "}", LAST_LINE),
            outside,
        )
        assertTrue(rendered.endsWith("\n$LAST_LINE\n"))
        assertEquals(1, rendered.lines().count { it == LAST_LINE })
    }

    @Test
    fun theCommandCopiesTheScriptFromTheAppAndRunsTheCopyOnlyWhenItIsWhole() {
        val copy = "/data/local/tmp/pa-start.sh"
        assertEquals(
            "adb shell \"if content read --uri content://$OTHER_PACKAGE.helper/${UsbStartScript.SCRIPT_PATH} > $copy " +
                "&& grep -qxF '$LAST_LINE' $copy; then sh $copy; " +
                "else echo 'start-helper: copying the script failed' >&2; exit 1; fi\"",
            UsbStartScript.command(commandTemplate, OTHER_PACKAGE),
        )
        assertEquals(
            UsbStartScript.command(commandTemplate, context.packageName),
            UsbStartScript(context).command(),
        )
    }

    /** Within its double quotes, cmd.exe, PowerShell, bash and zsh change nothing. */
    @Test
    fun theCommandReadsTheSameInEveryComputerShell() {
        val command = UsbStartScript.command(commandTemplate, OTHER_PACKAGE)
        val quoted = command.removePrefix("adb shell \"").removeSuffix("\"")
        assertEquals("", quoted.filter { it in "\"$`%!^\\" })
        assertTrue("ASCII only", commandTemplate.all { it.code < ASCII_END })
    }

    private companion object {
        const val OTHER_PACKAGE = "org.example.agent"
        const val ASCII_END = 128

        /** The script's last line, which the command looks for in the copy. */
        const val LAST_LINE = "start_helper; }"

        val HEX_64 = Regex("[0-9a-fA-F]{64}")

        /**
         * Every command that names the nonce, once each and in this order: it is made from
         * /dev/urandom, its length checked, its SHA-256 taken, and it is piped into the helper. Only
         * the builtin echo gets it as an argument, piped into sha256sum or the helper's stdin.
         */
        val NONCE_COMMANDS =
            listOf(
                "nonce=\$(od -An -N32 -tx1 /dev/urandom | tr -d ' \\n')",
                "[ \"\${#nonce}\" -eq 64 ] || fail \"could not read 32 random bytes\"",
                "hash=\$(echo -n \"\$nonce\" | sha256sum | cut -d ' ' -f 1)",
                "echo \"\$nonce\" | CLASSPATH=\"\$apk\" setsid app_process /system/bin " +
                    "--nice-name=\"\$name\" \"\$main\" \"\$pkg\" > /dev/null 2>&1 &",
            )
        val NONCE_WORD = Regex("""\bnonce\b""")

        /**
         * What passes values on without naming them, or changes what a command name runs: exports,
         * references, eval, aliases, shell options (tracing, allexport), another PATH, other code.
         */
        val UNNAMED_PASSING =
            Regex("""\b(export|typeset|local|nameref|readonly|alias|eval|source)\b|\bset\s+[-+]|\$\{!|\bPATH=|^\.\s""")

        /** A function definition, `name() {` or `function name`; its name is in group 1 or 2. */
        val FUNCTION = Regex("""^(?:function\s+([A-Za-z_]\w*)|([A-Za-z_]\w*)\s*\(\s*\))""")
        val FUNCTIONS = setOf("fail", "new_pid", "runs", "start_helper")

        /** The script's commands: comment lines dropped, continued lines joined. */
        fun commands(script: String): List<String> =
            script
                .replace("\\\n", " ")
                .lines()
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }

        /**
         * The commands that may put the nonce where other processes can read it: one that names it
         * and is none of [NONCE_COMMANDS], one of [UNNAMED_PASSING], a function other than
         * [FUNCTIONS] (an `echo` or `sha256sum` that is not the phone's).
         */
        fun violations(script: String): List<String> =
            commands(script).filter { command ->
                val function =
                    FUNCTION
                        .find(command)
                        ?.groupValues
                        ?.drop(1)
                        ?.firstOrNull { it.isNotEmpty() }
                (NONCE_WORD.containsMatchIn(command) && command !in NONCE_COMMANDS) ||
                    UNNAMED_PASSING.containsMatchIn(command) ||
                    (function != null && function !in FUNCTIONS)
            }
    }
}
