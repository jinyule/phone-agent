package dev.phoneagent.app.model

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** A [ModelServices.reset] while [dir] keeps only the permissions [kept] allows; they come back after it. */
internal fun ModelServices.resetWhile(
    dir: File,
    kept: (PosixFilePermission) -> Boolean,
): ResetResult {
    val path = dir.toPath()
    val before = Files.getPosixFilePermissions(path)
    Files.setPosixFilePermissions(path, before.filter(kept).toSet())
    return try {
        runBlocking { reset() }
    } finally {
        Files.setPosixFilePermissions(path, before)
    }
}
