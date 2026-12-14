/*
 * Adapted from Mika, app/src/main/java/com/wangzan101/mika/cap/phone/a11y/SystemPickers.kt
 * (https://github.com/wangzan101/Mika, commit 9cef3750addd20b2af9e3214a8f5e56301670174),
 * Copyright 2026 wangzan101, licensed under the Apache License, Version 2.0 (see NOTICE): the
 * system picker intents resolved to packages (AndroidScreenSystem.resolvePickers).
 * Modified by PhoneAgent contributors: rewritten in English, merged into PhoneAgent's own
 * classes, deprecated PackageManager calls replaced on API 33+.
 *
 * Portions adapted from Mika (commit d756686,
 * app/src/main/java/com/wangzan101/mika/cap/phone/a11y/AndroidScreen.kt), same copyright and
 * license: the home apps resolved from the HOME intent (AndroidScreenSystem.resolveHomes).
 * Modified by PhoneAgent contributors: rewritten in English, home activities of negative priority
 * left out.
 */
package dev.phoneagent.app.adapters.screen

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import dev.phoneagent.core.ports.ActionOutcome
import java.util.concurrent.ConcurrentHashMap

/**
 * Device services [AndroidScreen] uses besides the accessibility tree. Injected so the privileged
 * helper (M2) can take over [start] and [clipboard] for background displays, and so tests can fake them.
 */
internal interface ScreenSystem {
    /** This app's package (own-UI guard). */
    val ownPackage: String

    /** The user's clipboard. */
    val clipboard: ClipboardAccess

    /** Milliseconds since boot, not counting deep sleep (a monotonic clock). */
    fun uptimeMs(): Long

    /** The device is locked or its screen is off (phase1 D11). */
    fun locked(): Boolean

    /** Packages that host system pickers: permission dialogs, choosers, document and photo pickers. */
    fun pickerPackages(): Set<String>

    /** Packages of the home apps (launchers), as the HOME intent resolves them; none is written in. */
    fun homePackages(): Set<String>

    /** Whether [className] is an activity of [packageName]. */
    fun isActivity(
        packageName: String,
        className: String,
    ): Boolean

    /** The launcher intent of [packageName], or `null` when it is not installed or has no launcher activity. */
    fun launchIntent(packageName: String): Intent?

    /**
     * Package of the activity [intent] resolves to (the system resolver when ambiguous), or `null`
     * when none is visible.
     */
    fun resolvedPackage(intent: Intent): String?

    /**
     * Starts [intent] on [displayId]. [cold] asks for the app's process to be restarted first; only
     * the helper can, the app's own start leaves it to the intent's CLEAR_TASK.
     */
    fun start(
        intent: Intent,
        displayId: Int,
        cold: Boolean,
    ): StartResult
}

/** Result of [ScreenSystem.start]. */
internal sealed interface StartResult {
    /** The system accepted the start. */
    data object Started : StartResult

    /**
     * Started, but a cold start was asked for and the helper did not confirm it restarted the
     * process: the app has, or may have, tasks elsewhere, or the restart failed or could not be
     * confirmed. The helper does not say which.
     */
    data object StartedWarm : StartResult

    /** No activity handles the intent. */
    data object NotFound : StartResult

    /** Not started, for a known kind of [refusal]; the model is told the kind in fixed words. */
    data class Refused(
        val refusal: ActionOutcome.LaunchRefusal,
    ) : StartResult

    /** Not started, or whether it was cannot be told, for [reason] in English, the whole status line. */
    data class Failed(
        val reason: String,
    ) : StartResult

    /** The system refused, e.g. a permission or background-start restriction; [detail] in English. */
    data class Denied(
        val detail: String,
    ) : StartResult
}

/**
 * The user's clipboard, saved and restored around a paste (phase1 §3.3 input fallback).
 * Implementations never throw.
 */
internal interface ClipboardAccess {
    /**
     * The current clip, or `null` when it cannot be read and so could not be restored
     * (Android 10+ hides the clipboard from apps in the background).
     */
    fun save(): SavedClip?

    /** Replaces the clip with [text]; [sensitive] hides it from clipboard previews (API 33+). */
    fun put(
        text: String,
        sensitive: Boolean,
    ): Boolean

    /**
     * Puts [saved] back; returns whether it is back. Never throws: when it cannot be put back, this
     * app's own clip is cleared rather than left behind.
     */
    fun restore(saved: SavedClip): Boolean
}

/** A clip saved by [ClipboardAccess.save]; [clip] is `null` when the clipboard was empty. */
internal class SavedClip(
    val clip: ClipData?,
)

/** [ScreenSystem] backed by the app's own [Context] (main display, no privileged helper). */
internal class AndroidScreenSystem(
    context: Context,
) : ScreenSystem {
    private val app = context.applicationContext
    private val pm: PackageManager = app.packageManager
    private val activities = ConcurrentHashMap<String, Boolean>()
    private val pickers: Set<String> by lazy(::resolvePickers)
    private val homes: Set<String> by lazy(::resolveHomes)

    override val ownPackage: String = app.packageName

    override val clipboard: ClipboardAccess = AndroidClipboard(app.getSystemService(ClipboardManager::class.java))

    override fun uptimeMs(): Long = SystemClock.uptimeMillis()

    override fun locked(): Boolean {
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val power = app.getSystemService(PowerManager::class.java)
        return keyguard?.isKeyguardLocked == true || power?.isInteractive == false
    }

    override fun pickerPackages(): Set<String> = pickers

    override fun homePackages(): Set<String> = homes

    override fun isActivity(
        packageName: String,
        className: String,
    ): Boolean =
        activities.getOrPut("$packageName/$className") {
            try {
                activityInfo(ComponentName(packageName, className))
                true
            } catch (expectedNotActivity: PackageManager.NameNotFoundException) {
                // Dialogs and popups also send window-state changes; their class is not an activity.
                false
            }
        }

    override fun launchIntent(packageName: String): Intent? = pm.getLaunchIntentForPackage(packageName)

    override fun resolvedPackage(intent: Intent): String? {
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        return info?.activityInfo?.packageName
    }

    override fun start(
        intent: Intent,
        displayId: Int,
        cold: Boolean,
    ): StartResult {
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        return try {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), options)
            StartResult.Started
        } catch (expectedNoHandler: ActivityNotFoundException) {
            // Nothing handles the intent (e.g. no calendar app): an expected outcome for the model.
            StartResult.NotFound
        } catch (refused: SecurityException) {
            // Background-start limits or a protected activity: reported, not retried.
            StartResult.Denied(refused.message ?: "SecurityException")
        }
    }

    private fun activityInfo(component: ComponentName) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getActivityInfo(component, 0)
        }

    // Adapted from Mika's SystemPickers (Apache-2.0, see NOTICE). Modified by PhoneAgent contributors.
    private fun resolvePickers(): Set<String> {
        val intents =
            buildList {
                add(Intent(ACTION_REQUEST_PERMISSIONS))
                add(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain"), null))
                add(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Intent(MediaStore.ACTION_PICK_IMAGES))
            }
        return intents.mapNotNull(::resolvedPackage).toSet() + SYSTEM_PACKAGE
    }

    // Adapted from Mika's AndroidScreen.homeApps (Apache-2.0, see NOTICE). Modified by PhoneAgent
    // contributors: a HOME activity of negative priority is not a home app (Settings' FallbackHome
    // is one at -1000, shown only until the real home app is up after a boot).
    private fun resolveHomes(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val found =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(home, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(home, 0)
            }
        return found.filter { it.priority >= 0 }.map { it.activityInfo.packageName }.toSet()
    }

    private companion object {
        /** Hosts the platform's own resolver and chooser activities. */
        const val SYSTEM_PACKAGE = "android"
        const val ACTION_REQUEST_PERMISSIONS = "android.content.pm.action.REQUEST_PERMISSIONS"
    }
}

/** [ClipboardAccess] over the platform [ClipboardManager]. */
internal class AndroidClipboard(
    private val manager: ClipboardManager?,
) : ClipboardAccess {
    override fun save(): SavedClip? {
        // A background app reads null whether or not the clipboard is empty, so null cannot be restored safely.
        val clip = manager?.primaryClip ?: return null
        return SavedClip(clip)
    }

    override fun put(
        text: String,
        sensitive: Boolean,
    ): Boolean {
        val target = manager ?: return false
        val clip = ClipData.newPlainText(CLIP_LABEL, text)
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        target.setPrimaryClip(clip)
        return true
    }

    // Restoring must never throw (ClipboardAccess contract), whatever the clipboard service throws.
    @Suppress("TooGenericExceptionCaught")
    override fun restore(saved: SavedClip): Boolean {
        val target = manager ?: return false
        val clip = saved.clip
        val restored =
            try {
                if (clip != null) target.setPrimaryClip(clip) else target.clearPrimaryClip()
                true
            } catch (refused: RuntimeException) {
                // The user's clip may hold a content URI this app cannot grant (SecurityException),
                // or the clipboard service failed; the caller reports it.
                Log.w(TAG, "the user's clip could not be put back", refused)
                false
            }
        if (!restored) clearOwn(target)
        return restored
    }

    /** Clears the clipboard while it still holds this app's clip (typed passwords must not stay). */
    @Suppress("TooGenericExceptionCaught")
    private fun clearOwn(target: ClipboardManager) {
        try {
            if (target.primaryClipDescription?.label == CLIP_LABEL) target.clearPrimaryClip()
        } catch (failed: RuntimeException) {
            // Nothing more can be done about the clipboard; the failure to restore is reported already.
            Log.w(TAG, "this app's clip could not be cleared", failed)
        }
    }

    private companion object {
        const val CLIP_LABEL = "PhoneAgent"
        const val TAG = "PhoneAgentClipboard"
    }
}
