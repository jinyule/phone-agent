package dev.phoneagent.eval.device

/**
 * An [Adb] that records each command as its line, the [AdbCommand.args] joined by spaces, and
 * answers from a script: [answer] queues outputs for a line, the last one repeating. A line with no
 * script prints nothing and exits 0. A line given a [state] answers from it instead, and a line given
 * an [effect] runs it after the answer, so a test can have one command change what another reads.
 */
internal class FakeAdb : Adb {
    /** The lines run so far, in order. */
    val lines: MutableList<String> = mutableListOf()

    /** The stdin of each command that had one, in order. */
    val stdins: MutableList<ByteArray> = mutableListOf()

    private val script = mutableMapOf<String, ArrayDeque<AdbOutput>>()
    private val states = mutableMapOf<String, () -> AdbOutput>()
    private val effects = mutableMapOf<String, () -> Unit>()

    /** Answers [line] with what [output] gives each time, before any script of it. */
    fun state(
        line: String,
        output: () -> AdbOutput,
    ) {
        states[line] = output
    }

    /** Runs [effect] each time [line] is run, after its answer is taken. */
    fun effect(
        line: String,
        effect: () -> Unit,
    ) {
        effects[line] = effect
    }

    /** Answers [line] with [outputs] in turn, then with the last one again. */
    fun answer(
        line: String,
        vararg outputs: AdbOutput,
    ) {
        script.getOrPut(line) { ArrayDeque() }.addAll(outputs)
    }

    /** Answers [line] with [stdout] and exit code 0. */
    fun answer(
        line: String,
        stdout: String,
    ): Unit = answer(line, out(stdout))

    override fun run(command: AdbCommand): AdbOutput {
        val line = command.args.joinToString(" ")
        lines += line
        command.stdin?.let { stdins += it }
        val queue = script[line]
        val output =
            states[line]?.invoke() ?: when {
                queue == null -> out("")
                queue.size > 1 -> queue.removeFirst()
                else -> queue.first()
            }
        effects[line]?.invoke()
        return output
    }
}

/**
 * The words the device's `sh` reads from the [args] of a `shell` or an `exec-out`: adb joins the
 * arguments of either with spaces, those of `exec-out` after the first each quoted by adb itself.
 */
internal fun deviceWords(args: List<String>): List<String> {
    val given = args.drop(1)
    val line = if (args[0] == "exec-out") given.take(1) + given.drop(1).map(::shQuote) else given
    return shWords(line.joinToString(" "))
}

/** The words of [line], in which only `'` and `\` quote anything. */
private fun shWords(line: String): List<String> {
    val words = mutableListOf(StringBuilder())
    var quoted = false
    var at = 0
    while (at < line.length) {
        val char = line[at++]
        when {
            char == '\'' -> quoted = !quoted
            quoted -> words.last().append(char)
            char == '\\' -> words.last().append(line[at++])
            char == ' ' -> words += StringBuilder()
            else -> words.last().append(char)
        }
    }
    return words.map(StringBuilder::toString)
}

/** An output with [stdout], [exit] and [stderr]. */
internal fun out(
    stdout: String,
    exit: Int = 0,
    stderr: String = "",
): AdbOutput = AdbOutput(exit, stdout.toByteArray(), stderr)

/** The line of `adb shell` with [words], none of which holds a `'`. */
internal fun sh(vararg words: String): String = (listOf("shell") + words.map { "'$it'" }).joinToString(" ")

/** The line [command] runs as, for scripting a [FakeAdb] where the quoting is tested elsewhere. */
internal fun line(command: AdbCommand): String = command.args.joinToString(" ")
