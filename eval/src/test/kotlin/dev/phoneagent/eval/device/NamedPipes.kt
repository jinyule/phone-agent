package dev.phoneagent.eval.device

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Makes a named pipe at [path] with `mkfifo`, which the JDK cannot make; eval starts processes in
 * this package only. Needs a POSIX system; fails when mkfifo does not finish in time or fails.
 */
internal fun makeNamedPipe(path: Path) {
    val mkfifo = ProcessBuilder("mkfifo", path.toString()).redirectErrorStream(true).start()
    check(mkfifo.waitFor(MKFIFO_SECONDS, TimeUnit.SECONDS) && mkfifo.exitValue() == 0) { "mkfifo $path failed" }
}

private const val MKFIFO_SECONDS = 10L
