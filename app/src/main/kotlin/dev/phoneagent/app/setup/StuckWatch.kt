package dev.phoneagent.app.setup

import android.content.ContentResolver
import android.database.ContentObserver
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Watches for our accessibility service listed but not bound ("crashed", design §4.3): when that
 * holds [graceMs] after the watch starts, after a change of the settings ([changes]) or after one
 * of the binding ([service]), [onStuck] is told. Each change starts the grace over; only what holds
 * when it ends counts, as [listed] reads it then.
 */
internal class StuckWatch(
    private val listed: () -> Boolean,
    private val service: StateFlow<Any?>,
    private val changes: Flow<Unit>,
    private val graceMs: Long,
    private val onStuck: () -> Unit,
) {
    /** Watches in [scope] until it ends; [listed] runs there, so the scope must allow blocking. */
    fun start(scope: CoroutineScope): Job =
        scope.launch {
            // The binding as it is now comes first: that is the start.
            merge(service.map {}, changes).collectLatest {
                delay(graceMs)
                if (service.value == null && listed()) onStuck()
            }
        }
}

/**
 * Whether [settings] list the service [className] of [packageName] in
 * `enabled_accessibility_services`: the user's choice. `accessibility_enabled` is not read: the
 * system keeps it to whether some service is bound or being bound, and clears it when ours crashed
 * (design §4.3, decisions 11-21 02:3x).
 */
internal fun serviceListed(
    settings: SecureSettings,
    packageName: String,
    className: String,
): Boolean =
    AccessibilityList.contains(
        settings.string(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        packageName,
        className,
    )

/** Each change of the accessibility settings [resolver] reports, while collected. */
internal fun accessibilityChanges(resolver: ContentResolver): Flow<Unit> =
    callbackFlow {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    trySend(Unit)
                }
            }
        for (name in listOf(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, Settings.Secure.ACCESSIBILITY_ENABLED)) {
            resolver.registerContentObserver(Settings.Secure.getUriFor(name), false, observer)
        }
        awaitClose { resolver.unregisterContentObserver(observer) }
    }.conflate()
