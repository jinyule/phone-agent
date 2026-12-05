package dev.phoneagent.app.model.credential

import java.io.File

/** Where the app keeps its API keys: in `noBackupFilesDir`, never in a backup. */
internal fun credentialsDir(noBackupDir: File): File = File(noBackupDir, "credentials")

/** Where the app keeps its ChatGPT sign-in records: in `noBackupFilesDir`, apart from the API keys. */
internal fun chatGptVaultDir(noBackupDir: File): File = File(noBackupDir, "chatgpt")
