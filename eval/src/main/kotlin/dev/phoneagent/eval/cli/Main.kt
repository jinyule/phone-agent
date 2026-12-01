package dev.phoneagent.eval.cli

import dev.phoneagent.core.ExcludeFromCoverage
import kotlin.system.exitProcess

/** Runs [runCli] with the process's arguments and exits with its code. */
@ExcludeFromCoverage(reason = "the process entry point: it only exits with the code runCli returns")
internal fun main(args: Array<String>): Unit = exitProcess(runCli(args.asList(), System.out, System.err))
