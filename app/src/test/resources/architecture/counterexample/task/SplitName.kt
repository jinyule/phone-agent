package dev.phoneagent.app.task

// Rejected: a qualified name split over lines, a comment between its parts, is still one name.
internal fun splitName() =
    dev.phoneagent.core // the server
        .protocol
        .ClientConfig()
