package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The names the user knows apps by: each one's label, else (none, a blank one, or the app is no
 * longer installed) its package name. Read from the package manager on [io].
 */
internal class AppNames(
    context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val pm = context.applicationContext.packageManager

    /** The names of [packages], in alphabetical order. */
    suspend fun of(packages: Set<String>): List<String> =
        withContext(io) { packages.map(::nameOf).sortedWith(String.CASE_INSENSITIVE_ORDER) }

    private fun nameOf(pkg: String): String {
        val info =
            try {
                pm.getApplicationInfo(pkg, 0)
            } catch (
                @Suppress("SwallowedException") uninstalled: PackageManager.NameNotFoundException,
            ) {
                // Its package name is all there is to show.
                return pkg
            }
        return pm
            .getApplicationLabel(info)
            .toString()
            .trim()
            .ifEmpty { pkg }
    }
}
