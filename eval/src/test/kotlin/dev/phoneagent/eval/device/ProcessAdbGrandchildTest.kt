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
 * stop file exists, holding them. Run returns at its deadline, not before, while the grandchild still
 * lives; the grandchild ends once let go, and by its stop, and the threads reading the outputs have ended
 * by then. The deadline counts from the grandchild's read of the request: the clock run is given leaves
 * out the wait for that, so a grandchild that is slow to start on a loaded machine does not use it up. A
 * request of more than [MAX_STDIN_BYTES] (4,096 bytes, the harness's own limit on a stdin; one of 4,097
 * bytes and one of 65,537 are tried) fails when its command is made, before adb starts. A grandchild also
 * ends by itself after [GRANDCHILD_TICKS] tenths of a second; no process gets a signal but the one
 * [ProcessAdb.run] destroys. Once macOS's pipe memory is used up (`kern.ipc.maxpipekva`), a
 * new pipe holds 512 bytes: the request does not fit, closing the stdin waits until the grandchild ends by
 * itself, and the test fails with the grandchild gone by then, ended [Ending.EXPIRED]. That comes from the
 * machine, not from a regression.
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
        val fake = fake("run")
        val clock = ReadyClock(fake)
        val started = System.nanoTime()
        val adb = ProcessAdb(fake.adb.toPath(), SERIAL, DEADLINE, clock)
        val failure = runCatching { adb.run(command) }.exceptionOrNull()
        val elapsed = Duration.ofNanos(System.nanoTime() - started - clock.waited)
        // Read as soon as run returned: what the grandchild showed by then, and whether it lives.
        val ready = fake.readiness()
        val alive = ready?.let { isAlive(it.pid) }
        val ending = letGo(fake, before)
        assertEquals(
            listOf(
                AdbException::class.java,
                "${command.line} did not end within $DEADLINE",
                true,
                REQUEST_LINE,
                ALL_THREE,
                true,
                Ending.STOPPED,
                emptySet<Thread>(),
            ),
            listOf(
                failure?.javaClass,
                failure?.message,
                elapsed >= DEADLINE,
                ready?.stdin,
                ready?.held,
                alive,
                ending,
                pipeThreads() - before,
            ),
            "after $elapsed, not counting ${Duration.ofNanos(clock.waited)} until the grandchild read the request",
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
     * Lets [fake]'s grandchild go and waits, only as long as a hang, until it is gone, if it started, and
     * no pipe thread is left but [before]; then how it ended.
     */
    private fun letGo(
        fake: GrandchildFake,
        before: Set<Thread>,
    ): Ending {
        fake.stop.createNewFile()
        val end = System.nanoTime() + HANG.toNanos()
        while (System.nanoTime() < end && !(gone(fake) && (pipeThreads() - before).isEmpty())) Thread.sleep(POLL_MS)
        return ending(fake)
    }

    /** [fake]'s grandchild did not start or no longer lives. */
    private fun gone(fake: GrandchildFake): Boolean {
        val pid = fake.pid() ?: return true
        return !isAlive(pid)
    }

    /**
     * How [fake]'s grandchild ended: it did not start, it still lives whatever record it left, or it is gone,
     * by its stop file, by itself, or with no record of either.
     */
    private fun ending(fake: GrandchildFake): Ending {
        val pid = fake.pid()
        return when {
            pid == null -> Ending.NOT_STARTED
            isAlive(pid) -> Ending.LIVES
            fake.stopped.exists() -> Ending.STOPPED
            fake.expired.exists() -> Ending.EXPIRED
            else -> Ending.DIED
        }
    }

    private fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)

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

/** How a grandchild ended, as the test sees it after letting it go. */
private enum class Ending { NOT_STARTED, STOPPED, EXPIRED, LIVES, DIED }

/**
 * [System.nanoTime] for a run of [fake], less the wait for its grandchild to read the request. The first
 * read, the run's deadline, tells the time as it is; the next one waits until the grandchild showed what it
 * read, or a [HANG] passed, and from then on the clock is behind by that wait, [waited] nanoseconds.
 */
private class ReadyClock(
    private val fake: GrandchildFake,
) : () -> Long {
    var waited = 0L
        private set
    private var reads = 0

    override fun invoke(): Long {
        reads++
        if (reads == 2) {
            val from = System.nanoTime()
            val end = from + HANG.toNanos()
            while (fake.readiness() == null && System.nanoTime() < end) Thread.sleep(POLL_MS)
            waited = System.nanoTime() - from
        }
        return System.nanoTime() - waited
    }
}

/**
 * What a grandchild showed once it read its stdin: the first line it read ([stdin], empty at the end of
 * the stream), which of its stdin, stdout and stderr are the fake adb's own ([held], `0`, `1` and `2` in
 * order), and its [pid].
 */
private class Readiness(
    val stdin: String,
    val held: String,
    val pid: Long,
)

/**
 * A fake adb in [home] that leaves [marker] and starts a shell, the grandchild, with its own stdin,
 * stdout and stderr; the fake waits on it. The grandchild leaves [pid], reads the first line of its stdin,
 * leaves [ready] (that line, then which of the three are the fake's), and waits until [stop] exists or
 * [GRANDCHILD_TICKS] tenths of a second passed, then leaves [stopped] if it saw [stop] before its count
 * ran out, or [expired]. A file appears whole, renamed into place.
 */
private class GrandchildFake(
    home: File,
) {
    val adb = File(home, "adb")
    val marker = File(home, "started")
    val stop = File(home, "stop")
    val stopped = File(home, "stopped")
    val expired = File(home, "expired")
    private val pidFile = File(home, "pid")
    private val ready = File(home, "ready")

    init {
        check(home.mkdirs()) { "cannot make $home" }
        val pidTemp = File(home, "pid.tmp")
        val readyTemp = File(home, "ready.tmp")
        // 7, 8 and 9 are the fake's stdin, stdout and stderr, kept only until the grandchild compared its own.
        val grandchild =
            "echo \$\$ > \"$pidTemp\"; mv \"$pidTemp\" \"$pidFile\"; " +
                "IFS= read -r line; held=; " +
                "[ /dev/fd/0 -ef /dev/fd/7 ] && held=\"\${held}0\"; " +
                "[ /dev/fd/1 -ef /dev/fd/8 ] && held=\"\${held}1\"; " +
                "[ /dev/fd/2 -ef /dev/fd/9 ] && held=\"\${held}2\"; " +
                "exec 7<&- 8>&- 9>&-; " +
                "printf \"%s\\n%s\\n\" \"\$line\" \"\$held\" > \"$readyTemp\"; mv \"$readyTemp\" \"$ready\"; " +
                "i=0; while [ ! -e \"$stop\" ] && [ \$i -lt $GRANDCHILD_TICKS ]; do sleep 0.1; i=\$((i+1)); done; " +
                "if [ \$i -lt $GRANDCHILD_TICKS ]; then touch \"$stopped\"; else touch \"$expired\"; fi"
        // With no job control, what runs in the background reads /dev/null unless its stdin is redirected:
        // the grandchild gets the fake's own through 7.
        adb.writeText(
            "#!/bin/sh\ncase \"$*\" in *dumpsys*) exit 0;; esac\ntouch '$marker'\n" +
                "exec 7<&0 8>&1 9>&2\nsh -c '$grandchild' 0<&7 &\nwait\n",
        )
        check(adb.setExecutable(true)) { "cannot make $adb executable" }
    }

    /** The grandchild's pid, once it started. */
    fun pid(): Long? =
        pidFile
            .takeIf { it.exists() }
            ?.readText()
            ?.trim()
            ?.toLong()

    /** What the grandchild showed once it read its stdin, or `null` before. */
    fun readiness(): Readiness? {
        if (!ready.exists()) return null
        val (stdin, held) = ready.readLines()
        return Readiness(stdin, held, checkNotNull(pid()) { "a grandchild was ready with no pid" })
    }
}

private const val SERIAL = "emulator-5554"

/** How a grandchild lives at most, in tenths of a second, should no test create its stop file. */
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

/** Only ends a wait for a grandchild that does not end or pipe threads that do not: both end once let go. */
private val HANG = Duration.ofSeconds(120)
