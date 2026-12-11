@file:Suppress("ktlint:standard:comment-wrapping")

package dev.phoneagent.app.task

import dev.phoneagent.core./* the server */protocol.ClientTasks

// Rejected: a comment inside an import does not hide the package it names.
internal fun commentInImport(tasks: ClientTasks) = tasks
