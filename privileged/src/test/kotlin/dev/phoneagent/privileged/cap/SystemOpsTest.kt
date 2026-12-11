package dev.phoneagent.privileged.cap

import android.content.Intent
import dev.phoneagent.privileged.MuteResult
import dev.phoneagent.privileged.StartResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Muting, through the Proxy, PrivilegedCore and SystemOps, with `appops` recorded instead of run
 * and answered by [AppOps]; and SystemOps on its own for what each write did ([MuteOutcome]).
 */
@RunWith(RobolectricTestRunner::class)
class SystemOpsTest {
    @get:Rule
    val folder = TemporaryFolder()
    private lateinit var helper: CapabilityHarness
    private val appOps = AppOps()

    @Before
    fun setUp() {
        helper = CapabilityHarness(stateDir = folder.root, commands = appops())
        helper.install(MUSIC)
    }

    @After
    fun close() {
        helper.close()
    }

    @Test
    fun onlyAnInstalledJavaPackageNameIsMuted() {
        val refused =
            listOf("10123", "u0a123", "--user", "-a", "com", "1com.example", "com..example", "com.example.gone", "")
        for (name in refused) {
            assertEquals("$name was muted", MuteResult.NOT_DONE, helper.core.setAudioMuted(name, true))
            assertEquals("$name was unmuted", MuteResult.NOT_DONE, helper.core.setAudioMuted(name, false))
        }
        assertEquals("appops never ran for a refused name", emptyList<List<String>>(), helper.commands.of("appops"))
    }

    @Test
    fun anInstalledPackageIsMutedAndReadBack() {
        assertEquals(MuteResult.DONE, helper.core.setAudioMuted(MUSIC, true))
        assertEquals(
            listOf(
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
                listOf("appops", "set", "--user", "0", MUSIC, "PLAY_AUDIO", "ignore"),
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
            ),
            helper.commands.of("appops"),
        )
    }

    @Test
    fun unmutingAPackageThisHelperNeverMutedDoesNothing() {
        assertEquals("nothing to undo is not a failure", MuteResult.DONE, helper.core.setAudioMuted(MUSIC, false))
        assertEquals("a mode somebody else set is left alone", emptyList<List<String>>(), helper.commands.of("appops"))
    }

    @Test
    fun unmutingRestoresTheEarlierModeOnceAndThenDoesNothing() {
        assertEquals(MuteResult.DONE, helper.core.setAudioMuted(MUSIC, true))
        assertEquals(MuteResult.DONE, helper.core.setAudioMuted(MUSIC, false))
        assertEquals(MuteResult.DONE, helper.core.setAudioMuted(MUSIC, false))
        assertEquals(
            listOf(
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
                listOf("appops", "set", "--user", "0", MUSIC, "PLAY_AUDIO", "ignore"),
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
                listOf("appops", "set", "--user", "0", MUSIC, "PLAY_AUDIO", "allow"),
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
            ),
            helper.commands.of("appops"),
        )
    }

    @Test
    fun eachMuteIsJudgedByTheModeReadBackAfterIt() {
        val observed =
            mapOf(
                "taken" to muted {},
                "dropped by the system" to muted { drops = true },
                "failed, nothing changed" to muted { setExit = 1 },
                "failed, but taken" to
                    muted {
                        setExit = 1
                        takenOnFailure = true
                    },
                "not read back" to muted { getExits += listOf(0, 1) },
                "read back as another mode" to muted { overwrite = "deny" },
            )
        val recorded = "[$MUSIC default]"
        val expected =
            mapOf(
                "taken" to "DONE, ledger $recorded",
                "dropped by the system" to "IGNORED, ledger []",
                "failed, nothing changed" to "NOT_DONE, ledger []",
                "failed, but taken" to "DONE, ledger $recorded",
                "not read back" to "UNCERTAIN, ledger $recorded",
                "read back as another mode" to "UNCERTAIN, ledger $recorded",
            )
        assertEquals(expected, observed)
    }

    @Test
    fun eachUnmuteIsJudgedByTheModeReadBackAfterIt() {
        val observed =
            mapOf(
                "restored" to unmuted {},
                "restored, the op then not set" to unmuted { prunes = true },
                "dropped by the system" to unmuted { drops = true },
                "failed, nothing changed" to unmuted { setExit = 1 },
                "not read back" to unmuted { getExits += 1 },
                "read back as another mode" to unmuted { overwrite = "deny" },
                "read back as an explicit default" to unmuted { overwrite = "default" },
            )
        val kept = "[$MUSIC default]"
        val expected =
            mapOf(
                "restored" to "DONE, ledger []",
                "restored, the op then not set" to "DONE, ledger []",
                "dropped by the system" to "IGNORED, ledger $kept",
                "failed, nothing changed" to "NOT_DONE, ledger $kept",
                "not read back" to "UNCERTAIN, ledger $kept",
                "read back as another mode" to "UNCERTAIN, ledger $kept",
                "read back as an explicit default" to "UNCERTAIN, ledger $kept",
            )
        assertEquals(expected, observed)
    }

    @Test
    fun aRestoreWritesAllowAndNeverDefaultWhetherTheModeWasUnsetOrAnExplicitDefault() {
        helper.install(RADIO)
        appOps.modes[RADIO] = "default"
        val dir = folder.newFolder()
        val ops = ops(dir)
        val muted = listOf(MUSIC, RADIO).map { ops.setAudioMuted(it, true) }
        val unmuted = ops.setAudioMuted(MUSIC, false)
        val restored = ops.unmuteAll()
        val restores =
            appOps.sets
                .filter { it.second != "ignore" }
                .map { "${it.first} ${it.second}" }
        assertEquals(
            "muted, unmuted, restored by unmuteAll, the restores written, the modes after, the ledger",
            listOf(
                "[DONE, DONE]",
                "DONE",
                "1",
                "[$MUSIC allow, $RADIO allow]",
                "{$MUSIC=allow, $RADIO=allow}",
                "[]",
            ),
            listOf("$muted", "$unmuted", "$restored", "$restores", "${appOps.modes.toSortedMap()}", ledgerIn(dir)),
        )
    }

    @Test
    fun eachMuteIsAnsweredWithWhatItsReadBackShows() {
        val answers =
            mapOf(
                "taken" to answered(MUSIC) {},
                "dropped by the system" to answered(RADIO) { drops = true },
                "failed" to answered(VIDEO) { setExit = 1 },
                "not read back" to answered(BOOKS) { getExits += listOf(0, 1) },
            )
        assertEquals(
            mapOf(
                "taken" to MuteResult.DONE,
                "dropped by the system" to MuteResult.IGNORED,
                "failed" to MuteResult.NOT_DONE,
                "not read back" to MuteResult.UNCERTAIN,
            ),
            answers,
        )
    }

    /** What the Proxy answers to muting [pkg] (installed first), with [appOps] set up by [setUp]. */
    private fun answered(
        pkg: String,
        setUp: AppOps.() -> Unit,
    ): Int {
        if (pkg != MUSIC) helper.install(pkg)
        appOps.reset()
        appOps.setUp()
        return helper.core.setAudioMuted(pkg, true)
    }

    @Test
    fun aMuteTheSystemDroppedLeavesNothingForReleaseAllToRestore() {
        appOps.drops = true
        assertEquals(MuteResult.IGNORED, helper.core.setAudioMuted(MUSIC, true))
        helper.core.releaseAll()
        assertEquals(
            "one write, read back, and nothing restored",
            listOf(
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
                listOf("appops", "set", "--user", "0", MUSIC, "PLAY_AUDIO", "ignore"),
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
            ),
            helper.commands.of("appops"),
        )
    }

    @Test
    fun unmuteAllCountsOnlyTheRestoresReadBack() {
        val dir = folder.newFolder()
        val ops = ops(dir)
        assertEquals(MuteOutcome.DONE, ops.setAudioMuted(MUSIC, true))
        appOps.drops = true
        assertEquals("a restore the system dropped", 0, ops.unmuteAll())
        assertEquals("still to restore", "[$MUSIC default]", ledgerIn(dir))
        appOps.drops = false
        assertEquals("restored once taken", 1, ops.unmuteAll())
        assertEquals("[]", ledgerIn(dir))
    }

    @Test
    fun aMuteAfterReleaseAllIsTakenAsBefore() {
        assertEquals(MuteResult.DONE, helper.core.setAudioMuted(MUSIC, true))
        helper.core.releaseAll()
        assertEquals("restored by releaseAll", "allow", appOps.modes[MUSIC])
        assertEquals("releaseAll on its own refuses nothing", MuteResult.DONE, helper.core.setAudioMuted(MUSIC, true))
        assertEquals("ignore", appOps.modes[MUSIC])
    }

    @Test
    fun onceShutdownHasBegunAMuteIsRefusedAndAnUnmuteStillRestores() {
        helper.install(RADIO)
        assertEquals(MuteResult.DONE, helper.core.setAudioMuted(MUSIC, true))
        helper.core.shutdown()
        val commands = helper.commands.of("appops").size
        assertEquals("a mute after shutdown()", MuteResult.NOT_DONE, helper.core.setAudioMuted(RADIO, true))
        assertEquals("no command for a refused mute", commands, helper.commands.of("appops").size)
        assertEquals("the ledger is left as it was", "[$MUSIC default]", ledgerIn(helper.stateDir))
        assertEquals("an unmute still restores", MuteResult.DONE, helper.core.setAudioMuted(MUSIC, false))
        assertEquals("allow", appOps.modes[MUSIC])
        assertEquals("[]", ledgerIn(helper.stateDir))
    }

    @Test
    fun aMuteWaitingWhileTheLastRestoreRunsIsRefusedOnceItGetsIn() {
        helper.install(RADIO)
        val restoring = CountDownLatch(1)
        val go = CountDownLatch(1)
        val dir = folder.newFolder()
        val ops =
            ops(dir) { command ->
                if (command[1] == "set" && command.last() == "allow") {
                    restoring.countDown()
                    go.await(WAIT_S, TimeUnit.SECONDS)
                }
                appOps.answer(command)
            }
        assertEquals(MuteOutcome.DONE, ops.setAudioMuted(MUSIC, true))
        ops.refuseMutes()
        var restored = -1
        val release = thread { restored = ops.unmuteAll() }
        assertTrue("the restore is under way", restoring.await(WAIT_S, TimeUnit.SECONDS))
        var answer: MuteOutcome? = null
        val mute = thread { answer = ops.setAudioMuted(RADIO, true) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        while (mute.state != Thread.State.BLOCKED && mute.isAlive && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals("the mute waits for the restore", Thread.State.BLOCKED, mute.state)
        go.countDown()
        release.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        mute.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertEquals(1, restored)
        assertEquals(MuteOutcome.NOT_DONE, answer)
        assertEquals("$RADIO was never set", listOf(MUSIC to "ignore", MUSIC to "allow"), appOps.sets)
        assertEquals("[]", ledgerIn(dir))
    }

    @Test
    fun aMuteThatWaitedSinceBeforeTheRefusalIsRefusedOnceItGetsIn() {
        // The mute is called and waits for the lock before the refusal; the refusal then gets the lock
        // first (here from the restore that holds it), as the helper's beginShutdown can.
        helper.install(RADIO)
        val restoring = CountDownLatch(1)
        val go = CountDownLatch(1)
        val dir = folder.newFolder()
        var self: SystemOps? = null
        val ops =
            ops(dir) { command ->
                if (command[1] == "set" && command.last() == "allow") {
                    restoring.countDown()
                    go.await(WAIT_S, TimeUnit.SECONDS)
                    self?.refuseMutes()
                }
                appOps.answer(command)
            }
        self = ops
        assertEquals(MuteOutcome.DONE, ops.setAudioMuted(MUSIC, true))
        var restored = -1
        val release = thread { restored = ops.unmuteAll() }
        assertTrue("the restore is under way", restoring.await(WAIT_S, TimeUnit.SECONDS))
        var answer: MuteOutcome? = null
        val mute = thread { answer = ops.setAudioMuted(RADIO, true) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        while (mute.state != Thread.State.BLOCKED && mute.isAlive && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals("the mute waits for the restore", Thread.State.BLOCKED, mute.state)
        go.countDown()
        release.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        mute.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertEquals(1, restored)
        assertEquals("a mute that waited since before the refusal", MuteOutcome.NOT_DONE, answer)
        assertEquals("$RADIO was never set", listOf(MUSIC to "ignore", MUSIC to "allow"), appOps.sets)
    }

    @Test
    fun aMuteThatChangedNothingLeavesAnEntryAnEarlierMuteMade() {
        // Only an entry this mute made is dropped; one an earlier mute left (not read back) stays to be restored.
        val changes: Map<String, AppOps.() -> Unit> =
            mapOf(
                "dropped by the system" to { drops = true },
                "failed, nothing changed" to { setExit = 1 },
            )
        val observed =
            changes.mapValues { (_, setUp) ->
                appOps.reset()
                appOps.drops = true
                appOps.getExits += listOf(0, 1)
                val dir = folder.newFolder()
                val ops = ops(dir)
                val first = ops.setAudioMuted(MUSIC, true)
                appOps.reset()
                appOps.setUp()
                "$first, then ${ops.setAudioMuted(MUSIC, true)}, ledger ${ledgerIn(dir)}"
            }
        assertEquals(
            mapOf(
                "dropped by the system" to "UNCERTAIN, then IGNORED, ledger [$MUSIC default]",
                "failed, nothing changed" to "UNCERTAIN, then NOT_DONE, ledger [$MUSIC default]",
            ),
            observed,
        )
    }

    @Test
    fun nothingIsMutedWhenTheLedgerCannotBeSaved() {
        helper.close()
        val unwritable = folder.newFile("not-a-directory")
        helper = CapabilityHarness(stateDir = unwritable, commands = appops())
        helper.install(MUSIC)
        val unrecorded = helper.core.setAudioMuted(MUSIC, true)
        assertEquals("a mute that could not be recorded could never be undone", MuteResult.NOT_DONE, unrecorded)
        val writes = helper.commands.of("appops").filter { it[1] == "set" }
        assertEquals("PLAY_AUDIO was never set", emptyList<List<String>>(), writes)
    }

    @Test
    fun aModeThatIsNoAppOpModeIsNotMutedNorRecorded() {
        helper.commands.answer = { command ->
            if (command.getOrNull(1) == "get") CommandResult(0, "PLAY_AUDIO: bogus") else CommandResult(0, "")
        }
        val unrestorable = helper.core.setAudioMuted(MUSIC, true)
        assertEquals("a mode that cannot be restored is not muted", MuteResult.NOT_DONE, unrestorable)
        val writes = helper.commands.of("appops").filter { it[1] == "set" }
        assertEquals("PLAY_AUDIO was never set", emptyList<List<String>>(), writes)
        val ledger =
            folder.root
                .listFiles()
                .orEmpty()
                .filter { it.name.startsWith("phoneagent_audio_mute") }
        assertTrue("nothing was written to the ledger: $ledger", ledger.all { it.readText().isBlank() })
    }

    @Test
    fun onlyWellFormedLedgerEntriesAreRestoredAtStartup() {
        helper.close()
        val dir = folder.newFolder("state")
        val ledger =
            listOf(
                "$MUSIC ignore",
                "10123 allow",
                "--user ignore",
                "u0a55 deny",
                "com.example.radio bogus_mode",
                "com.example.video foreground",
            )
        File(dir, "phoneagent_audio_mute_0").writeText(ledger.joinToString("\n", postfix = "\n"))
        helper = CapabilityHarness(stateDir = dir, commands = appops())
        assertEquals(
            listOf(
                listOf("appops", "set", "--user", "0", MUSIC, "PLAY_AUDIO", "ignore"),
                listOf("appops", "get", "--user", "0", MUSIC, "PLAY_AUDIO"),
                listOf("appops", "set", "--user", "0", "com.example.video", "PLAY_AUDIO", "foreground"),
                listOf("appops", "get", "--user", "0", "com.example.video", "PLAY_AUDIO"),
            ),
            helper.commands.of("appops"),
        )
    }

    @Test
    fun aPackageNameOf64KiBIsRefusedWithoutOverflowingTheStack() {
        // PackageNames once checked the shape with a regex repeating a group, which overflowed the stack.
        val malformed = "a.".repeat(KIB_64 / 2)
        val absent = "a.".repeat(KIB_64 / 2 - 1) + "aa"
        val installed = helper.install(malformed, activity = malformed + "Main")
        val display = helper.display()
        val observed =
            mapOf(
                "mute, ends in ." to outcome { helper.core.setAudioMuted(malformed, true) },
                "mute, not installed" to outcome { helper.core.setAudioMuted(absent, true) },
                "cold start, ends in ." to
                    outcome { helper.core.startActivity(display, Intent().setComponent(installed), 0, true) },
            )
        val expected =
            mapOf(
                "mute, ends in ." to "${MuteResult.NOT_DONE}",
                "mute, not installed" to "${MuteResult.NOT_DONE}",
                "cold start, ends in ." to "${StartResult.REFUSED}",
            )
        assertEquals(expected, observed)
        assertEquals("no command ran", emptyList<List<String>>(), helper.commands.commands)
    }

    private fun outcome(call: () -> Any): String =
        try {
            call().toString()
        } catch (overflow: StackOverflowError) {
            overflow.toString()
        }

    private fun appops(): RecordingCommands = RecordingCommands().apply { answer = appOps::answer }

    /** A SystemOps of its own, on [appOps] (or [commands]), with its ledger in [dir]. */
    private fun ops(
        dir: File,
        commands: CommandRunner = CommandRunner { appOps.answer(it) },
    ): SystemOps =
        SystemOps(
            helper.context,
            ServedApp(CapabilityHarness.APP, CapabilityHarness.APP_UID),
            commands,
            dir,
        )

    /** The ledger lines in [dir]. */
    private fun ledgerIn(dir: File): String =
        File(dir, "phoneagent_audio_mute_0")
            .takeIf { it.isFile }
            ?.readLines()
            .orEmpty()
            .toString()

    /** What muting [MUSIC] did, on a new SystemOps, with [appOps] set up by [setUp] first. */
    private fun muted(setUp: AppOps.() -> Unit): String {
        appOps.reset()
        appOps.setUp()
        val dir = folder.newFolder()
        return "${ops(dir).setAudioMuted(MUSIC, true)}, ledger ${ledgerIn(dir)}"
    }

    /** What unmuting [MUSIC] did after a mute that was taken, with [appOps] set up by [setUp] in between. */
    private fun unmuted(setUp: AppOps.() -> Unit): String {
        appOps.reset()
        val dir = folder.newFolder()
        val ops = ops(dir)
        assertEquals("the mute before the unmute", MuteOutcome.DONE, ops.setAudioMuted(MUSIC, true))
        appOps.setUp()
        return "${ops.setAudioMuted(MUSIC, false)}, ledger ${ledgerIn(dir)}"
    }

    /**
     * `PLAY_AUDIO` per package as the system keeps it: `get` prints it, or "No operations." when it
     * was never set; `set` changes it and exits [setExit]. [drops] makes `set` change nothing and
     * still exit [setExit], as on a vivo; a failing `set` changes it only with [takenOnFailure];
     * [overwrite] is what a `set` leaves instead of its mode. With [prunes], a `set` to `allow` leaves
     * the op not set, as a system that drops an op set back to its default does. [getExits] are the
     * exits of the next `get`s, in turn; then they exit 0.
     */
    private class AppOps {
        val modes = mutableMapOf<String, String>()
        var drops = false
        var setExit = 0
        var takenOnFailure = false
        var overwrite: String? = null
        var prunes = false
        val getExits = ArrayDeque<Int>()

        /** Every `set`, package to mode, in order, whether it changed anything or not. */
        val sets = mutableListOf<Pair<String, String>>()

        fun reset() {
            modes.clear()
            drops = false
            setExit = 0
            takenOnFailure = false
            overwrite = null
            prunes = false
            getExits.clear()
            sets.clear()
        }

        fun answer(command: List<String>): CommandResult {
            val pkg = command[PACKAGE]
            return when (command[1]) {
                "get" -> {
                    CommandResult(getExits.removeFirstOrNull() ?: 0, modes[pkg]?.let { "PLAY_AUDIO: $it" } ?: NONE)
                }

                "set" -> {
                    sets += pkg to command[MODE]
                    if (!drops && (setExit == 0 || takenOnFailure)) modes[pkg] = overwrite ?: command[MODE]
                    if (prunes && modes[pkg] == "allow") modes.remove(pkg)
                    CommandResult(setExit, "")
                }

                else -> {
                    error("unexpected appops command $command")
                }
            }
        }

        private companion object {
            const val PACKAGE = 4
            const val MODE = 6

            /** What `appops get` prints for a package with no PLAY_AUDIO mode set. */
            const val NONE = "No operations."
        }
    }

    @Test
    fun aColdStartNeverForceStopsAnInvalidPackageName() {
        // The package manager never hands out such a name; the force-stop target is checked anyway.
        val odd = helper.install("--user", activity = "--user.Main")
        val display = helper.display()
        assertEquals(StartResult.REFUSED, helper.core.startActivity(display, Intent().setComponent(odd), 0, true))
        assertEquals("no command ran", emptyList<List<String>>(), helper.commands.commands)
        assertEquals(emptyList<Pair<Intent, Int>>(), helper.bridge.atm.started)
    }

    private companion object {
        const val MUSIC = "com.example.music"
        const val RADIO = "com.example.radio"
        const val VIDEO = "com.example.video"
        const val BOOKS = "com.example.books"

        /** 64 KiB, in characters (the names are ASCII). */
        const val KIB_64 = 65_536

        /** How long a step of the concurrent cell may take before it counts as stuck. */
        const val WAIT_S = 10L
    }
}
