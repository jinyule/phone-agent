package dev.phoneagent.eval.device

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * [ProcessAdb] when what the adb process started outlives it and holds its stdin, stdout and stderr,
 * as an adb server it forks would: a fake adb, a `/bin/sh` script, starts a shell of its own, the
 * grandchild, with its own stdin, stdout and stderr, and waits on it. The grandchild reads the first
 * line of the request from that stdin, tells which of the three are the fake's own, then lives until its
 * stop file exists, holding them. Run returns at its deadline while the grandchild still lives, the
 * grandchild ends once let go, the threads reading the outputs have ended by then, and a request of more
 * than [MAX_STDIN_BYTES] (4,096 bytes, the harness's own limit on a stdin; one of 4,097 bytes and one of
 * 65,537 are tried) fails when its command is made, before adb starts. A grandchild also ends by itself
 * after [GRANDCHILD_TICKS] tenths of a second; no process gets a signal but the one [ProcessAdb.run]
 * destroys.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ProcessAdbGrandchildTest {
    @TempDir
    lateinit var dir: File

    private val fakes = mutableListOf<GrandchildFake>()

    @AfterEach
    fun stopTheGrandchildren() {
        fakes.forEach { it.stop.createNewFile() }
    }

    @Test
    fun `a grandchild holding the pipes holds up neither run nor the end of its threads`() {
        val before = pipeThreads()
        val command = ContentWriteStdin(REQUEST)
        // On a loaded machine the deadline may come before the grandchild read the request, or before
        // the request was written at all. Such a run shows nothing about a grandchild holding the pipes,
        // so it is let go and a new fake runs.
        val outcome =
            (1..RUN_TRIES).firstNotNullOfOrNull { n ->
                val fake = fake("run-$n")
                val adb = warmed(fake)
                val failure = runCatching { adb.run(command) }.exceptionOrNull()
                val ready = fake.readiness()
                val livesOn = !fake.ended.exists()
                letGo(fake, before)
                listOf(
                    failure?.javaClass,
                    failure?.message,
                    ready?.stdin,
                    ready?.held,
                    livesOn,
                    fake.ended.exists(),
                    pipeThreads() - before,
                ).takeIf { ready != null && !(ready.held == ALL_THREE && ready.stdin.isEmpty()) }
            }
        val late = "${command.line} did not end within $DEADLINE"
        assertEquals(
            listOf(AdbException::class.java, late, REQUEST_LINE, ALL_THREE, true, true, emptySet<Thread>()),
            checkNotNull(outcome) { "no grandchild read the request before run returned in $RUN_TRIES runs" },
        )
    }

    @Test
    fun `a request past the harness's stdin limit fails before adb starts`() {
        val fake = fake("limit")
        val adb = warmed(fake)
        val sizes = listOf(MAX_STDIN_BYTES + 1, FAR_PAST_THE_LIMIT)
        val outcomes =
            sizes.map { size ->
                fake.marker.delete()
                val failure = runCatching { adb.run(ContentWriteStdin(ByteArray(size))) }.exceptionOrNull()
                listOf(failure?.javaClass, failure?.message, fake.marker.exists())
            }
        assertEquals(
            sizes.map { size ->
                listOf(IllegalArgumentException::class.java, tooBig(size), false)
            },
            outcomes,
        )
    }

    /**
     * Lets [fake]'s grandchild go and waits, only as long as a hang, until it ended, if it started, and
     * no pipe thread is left but [before].
     */
    private fun letGo(
        fake: GrandchildFake,
        before: Set<Thread>,
    ) {
        fake.stop.createNewFile()
        val end = System.nanoTime() + HANG.toNanos()
        while (System.nanoTime() < end && !settled(fake, before)) Thread.sleep(POLL_MS)
    }

    /** [fake]'s grandchild ended, if it read its stdin, and no pipe thread is left but [before]. */
    private fun settled(
        fake: GrandchildFake,
        before: Set<Thread>,
    ): Boolean = (fake.readiness() == null || fake.ended.exists()) && (pipeThreads() - before).isEmpty()

    /** A new [GrandchildFake] in its own directory [name], stopped after the test at the latest. */
    private fun fake(name: String): GrandchildFake {
        assumeTrue(File("/bin/sh").canExecute(), "no /bin/sh to run a fake adb with")
        return GrandchildFake(File(dir, name)).also(fakes::add)
    }

    /**
     * [fake] as [ProcessAdb] with [DEADLINE], once run through its `dumpsys` branch: the first start of a
     * new script is slow.
     */
    private fun warmed(fake: GrandchildFake): ProcessAdb {
        val warm = ProcessAdb(fake.adb.toPath(), SERIAL, Duration.ofSeconds(WARM_S)).run(DumpsysWindowFocus)
        check(warm.exitCode == 0 && !fake.marker.exists()) { "the warm-up ran the fake's task: $warm" }
        return ProcessAdb(fake.adb.toPath(), SERIAL, DEADLINE)
    }

    private fun pipeThreads(): Set<Thread> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.isAlive && it.name == "adb-pipe" }
            .toSet()

    private fun tooBig(size: Int): String =
        "a request of $size bytes is more than $MAX_STDIN_BYTES, the harness's own limit on a stdin"
}

/**
 * What a grandchild showed once it read its stdin: the first line it read ([stdin], empty at the end of
 * the stream), and which of its stdin, stdout and stderr are the fake adb's own ([held], `0`, `1` and `2`
 * in order).
 */
private class Readiness(
    val stdin: String,
    val held: String,
)

/**
 * A fake adb in [home] that leaves [marker] and starts a shell, the grandchild, with its own stdin,
 * stdout and stderr; the fake waits on it. The grandchild reads the first line of its stdin, leaves
 * [ready] (that line, then which of the three are the fake's), waits until [stop] exists or
 * [GRANDCHILD_TICKS] tenths of a second passed, and leaves [ended]. [ready] appears whole, renamed into
 * place.
 */
private class GrandchildFake(
    home: File,
) {
    val adb = File(home, "adb")
    val marker = File(home, "started")
    val stop = File(home, "stop")
    val ended = File(home, "ended")
    private val ready = File(home, "ready")

    init {
        check(home.mkdirs()) { "cannot make $home" }
        val readyTemp = File(home, "ready.tmp")
        // 7, 8 and 9 are the fake's stdin, stdout and stderr, kept only until the grandchild compared its own.
        val grandchild =
            "IFS= read -r line; held=; " +
                "[ /dev/fd/0 -ef /dev/fd/7 ] && held=\"\${held}0\"; " +
                "[ /dev/fd/1 -ef /dev/fd/8 ] && held=\"\${held}1\"; " +
                "[ /dev/fd/2 -ef /dev/fd/9 ] && held=\"\${held}2\"; " +
                "exec 7<&- 8>&- 9>&-; " +
                "printf \"%s\\n%s\\n\" \"\$line\" \"\$held\" > \"$readyTemp\"; mv \"$readyTemp\" \"$ready\"; " +
                "i=0; while [ ! -e \"$stop\" ] && [ \$i -lt $GRANDCHILD_TICKS ]; do sleep 0.1; i=\$((i+1)); done; " +
                "touch \"$ended\""
        // With no job control, what runs in the background reads /dev/null unless its stdin is redirected:
        // the grandchild gets the fake's own through 7.
        adb.writeText(
            "#!/bin/sh\ncase \"$*\" in *dumpsys*) exit 0;; esac\ntouch '$marker'\n" +
                "exec 7<&0 8>&1 9>&2\nsh -c '$grandchild' 0<&7 &\nwait\n",
        )
        check(adb.setExecutable(true)) { "cannot make $adb executable" }
    }

    /** What the grandchild showed once it read its stdin, or `null` before. */
    fun readiness(): Readiness? {
        if (!ready.exists()) return null
        val (stdin, held) = ready.readLines()
        return Readiness(stdin, held)
    }
}

private const val SERIAL = "emulator-5554"

/** How long a grandchild lives at most, in tenths of a second, should no test create its stop file. */
private const val GRANDCHILD_TICKS = 600
private const val WARM_S = 10L
private const val POLL_MS = 20L

/** The first line of [REQUEST], which the grandchild reads. */
private const val REQUEST_LINE = "grandchild-stdin"

/** A request of [MAX_STDIN_BYTES]: [REQUEST_LINE], a line break, and zeros. */
private val REQUEST = "$REQUEST_LINE\n".toByteArray().copyOf(MAX_STDIN_BYTES)

/** A grandchild's stdin, stdout and stderr are all the fake adb's. */
private const val ALL_THREE = "012"

/** A request far past [MAX_STDIN_BYTES]: 65,537 bytes. */
private const val FAR_PAST_THE_LIMIT = 64 * 1024 + 1

private val DEADLINE = Duration.ofMillis(200)

/** How many fakes may lose the race to have a grandchild read the request before the deadline. */
private const val RUN_TRIES = 5

/** Only ends a wait for a grandchild that does not end or pipe threads that do not: both end once let go. */
private val HANG = Duration.ofSeconds(120)
