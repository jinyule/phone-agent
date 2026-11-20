package dev.phoneagent.eval.task

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.serializer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** Several problems in eval files, one per line, each an [EvalFileException] message. */
internal class InvalidEvalFilesException(
    val problems: List<EvalFileException>,
) : Exception(problems.joinToString("\n") { it.message.orEmpty() })

/** Loads task files; every problem of every file is reported, and nothing loads while any remains. */
internal class TaskLoader(
    private val rules: TaskRules,
) {
    /** The task in [text], read from [source] whose file name is [fileName]. */
    fun task(
        source: String,
        fileName: String,
        text: String,
    ): Task {
        val decoded = decodeOrThrow(source, text, serializer<Task>())
        val problems = rules.problems(decoded, fileName)
        if (problems.isNotEmpty()) throw InvalidEvalFilesException(problems)
        return decoded.value
    }

    /**
     * The tasks of every `.yaml` file directly in [dir], sorted by id; other files and directories
     * (the resources setup steps push) are not tasks. A file has a budget of [YamlTree.MAX_FILE_BYTES]
     * (262,144) bytes ([boundedYaml]): one longer has more code points than [YamlTree.MAX_CODE_POINTS]
     * and fails after one byte more is read to tell; the rest is not read.
     */
    fun tasks(dir: Path): List<Task> {
        val files =
            Files.list(dir).use { listing ->
                listing.filter { it.isRegularFile() && it.extension == "yaml" }.sorted().toList()
            }
        val problems = mutableListOf<EvalFileException>()
        val tasks = mutableListOf<Task>()
        for (file in files) {
            try {
                tasks += task(file.toString(), file.name, boundedYaml(file))
            } catch (invalid: InvalidEvalFilesException) {
                // Collected, so that one run reports every file.
                problems += invalid.problems
            }
        }
        if (problems.isNotEmpty()) throw InvalidEvalFilesException(problems)
        return tasks.sortedBy { it.id }
    }
}

/**
 * The text of the YAML [file] (a task, a device profile), UTF-8 as a plain read decodes it, within a
 * budget of [YamlTree.MAX_FILE_BYTES] (262,144) bytes: a longer file is an [InvalidEvalFilesException]
 * once one byte more is read to tell, and the rest is not read. Its IOException is the caller's.
 */
internal fun boundedYaml(file: Path): String {
    val limit = YamlTree.MAX_FILE_BYTES
    // The budget and one byte to tell a longer file; no more.
    val bytes = Files.newInputStream(file).use { it.readNBytes(limit + 1) }
    if (bytes.size > limit) throw InvalidEvalFilesException(listOf(YamlTree.tooLarge("$file")))
    return String(bytes, Charsets.UTF_8)
}

/** [EvalYaml.decode], with its problem as an [InvalidEvalFilesException]. */
internal fun <T> decodeOrThrow(
    source: String,
    text: String,
    deserializer: DeserializationStrategy<T>,
): Decoded<T> =
    try {
        EvalYaml.decode(source, text, deserializer)
    } catch (invalid: EvalFileException) {
        throw InvalidEvalFilesException(listOf(invalid))
    }
