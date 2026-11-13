package dev.phoneagent.eval.web

// Rejected: starting a process outside eval.device.
internal fun list() = ProcessBuilder("ls").start()
