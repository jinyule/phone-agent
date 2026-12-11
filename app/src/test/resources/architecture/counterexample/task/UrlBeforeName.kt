@file:Suppress("ktlint:standard:chain-method-continuation")

package dev.phoneagent.app.task

// Rejected: the slashes inside a string start no comment, so the name after it on the line is read.
internal fun urlBeforeName() = "http://127.0.0.1/mcp" to dev.phoneagent.core.protocol.ClientConfig()
