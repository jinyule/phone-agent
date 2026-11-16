package dev.phoneagent.eval.web

// Rejected: a process started another way (wp04 S9).
internal fun spawn() = Runtime.getRuntime().exec(arrayOf("true"))
