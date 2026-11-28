/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt, `setAudioMuted` /
 * `recoverMuted` / `appops`).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: grantSelf lives next to it with its own allow-list and a
 * read-back, and the ledger is restored at startup from a file named after the app's uid.
 */
package dev.phoneagent.privileged.cap

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import dev.phoneagent.privileged.GrantResult
import java.io.File

/**
 * The two app-wide changes the helper makes for the agent: muting an app while it runs on a
 * background display (research §2.4 step 8) and granting the app `WRITE_SECURE_SETTINGS` so
 * onboarding needs one manual step (phase1-architecture D4).
 *
 * Both use a platform command with arguments this process builds; see [ShellCommands] for why
 * there is no general "run a command" path. Every mute is written to a ledger, so a helper that is
 * killed while apps are muted does not leave them silent.
 */
internal class SystemOps(
    private val context: Context,
    app: ServedApp,
    private val commands: CommandRunner,
    stateDir: File,
) {
    private val appPackage = app.packageName
    private val appUser = app.user
    private val lock = Any()
    private val ledger = AudioMuteLedger(MuteFile(File(stateDir, "phoneagent_audio_mute_$appUser")))

    /**
     * Mutes or unmutes [pkg] through the `PLAY_AUDIO` app-op, and says what that did as read back
     * afterwards ([MuteOutcome]). A [pkg] that is not an installed package ([PackageNames]) is
     * [MuteOutcome.NOT_DONE] without any command.
     */
    fun setAudioMuted(
        pkg: String?,
        muted: Boolean,
    ): MuteOutcome {
        val problem = PackageNames.problem(context, pkg)
        if (problem != null) {
            Log.w(TAG, "setAudioMuted refused: $problem")
            return MuteOutcome.NOT_DONE
        }
        return synchronized(lock) { if (muted) mute(checkNotNull(pkg)) else unmute(checkNotNull(pkg)) }
    }

    /**
     * Mutes [pkg] once the mode it had is in the ledger. A mute that changed nothing (not written,
     * or dropped by the system) leaves nothing to restore, so an entry this call made is dropped.
     */
    private fun mute(pkg: String): MuteOutcome {
        val known = pkg in ledger
        val before = recordedMode(pkg) ?: return MuteOutcome.NOT_DONE
        val outcome = write(pkg, MUTED, before)
        if (!known && (outcome == MuteOutcome.NOT_DONE || outcome == MuteOutcome.IGNORED)) ledger.remove(pkg)
        return outcome
    }

    /**
     * The mode [pkg] had before this helper muted it, from the ledger, or read and saved first when
     * it is not there. Null when it cannot be: there would be nothing to restore later, so the
     * caller does not mute at all.
     */
    private fun recordedMode(pkg: String): String? {
        ledger[pkg]?.let { return it }
        val before = appops("get", pkg)
        val mode = AudioMuteLedger.parseMode(before.output)
        return mode.takeIf { before.ok && AudioMuteLedger.isMode(it) && ledger.put(pkg, it) }
    }

    /**
     * Restores the mode [pkg] had before this helper muted it, and forgets it once that is read
     * back. A package with no entry in the ledger was not muted by this helper: nothing is written,
     * so a mode somebody else set stays, and that is [MuteOutcome.DONE].
     */
    private fun unmute(pkg: String): MuteOutcome {
        val prior = ledger[pkg] ?: return MuteOutcome.DONE
        val outcome = write(pkg, AudioMuteLedger.restoreMode(prior), MUTED)
        if (outcome == MuteOutcome.DONE) ledger.remove(pkg)
        return outcome
    }

    /**
     * Unmutes everything this helper muted, each package on its own: one whose restored mode is
     * not read back stays in the ledger for the next call. Returns how many packages were restored.
     */
    fun unmuteAll(): Int =
        synchronized(lock) {
            val pending = ledger.packages()
            ledger.restoreAll { pkg, mode -> write(pkg, mode, before = null) == MuteOutcome.DONE }
            pending.size - ledger.packages().size
        }

    /** Restores mutes left behind by an earlier helper (its process may have been killed). */
    fun recoverMutes() {
        val left = synchronized(lock) { ledger.packages() }
        if (left.isEmpty()) return
        Log.i(TAG, "restoring audio for $left left muted by an earlier helper")
        unmuteAll()
    }

    /**
     * Sets [pkg]'s `PLAY_AUDIO` to [mode] and reads it back: the mode the system then reports
     * decides, not the command's status, because a system may drop the shell user's write and
     * still report success. Done only when the read shows [mode] in effect
     * ([AudioMuteLedger.shows]); the read showing [before], the mode it had (when known, as the
     * ledger keeps it), means the write changed nothing.
     */
    private fun write(
        pkg: String,
        mode: String,
        before: String?,
    ): MuteOutcome {
        val set = appops("set", pkg, mode)
        val back = appops("get", pkg)
        val now = AudioMuteLedger.parseMode(back.output)
        val outcome =
            when {
                !back.ok || !AudioMuteLedger.isMode(now) -> MuteOutcome.UNCERTAIN
                AudioMuteLedger.shows(back.output, mode) -> MuteOutcome.DONE
                now != before -> MuteOutcome.UNCERTAIN
                set.ok -> MuteOutcome.IGNORED
                else -> MuteOutcome.NOT_DONE
            }
        if (outcome != MuteOutcome.DONE) {
            Log.w(TAG, "$outcome: PLAY_AUDIO of $pkg reads '$now' (exit ${back.code}), set $mode exited ${set.code}")
        }
        return outcome
    }

    private fun appops(
        verb: String,
        pkg: String,
        mode: String? = null,
    ): CommandResult = commands.run(listOf("appops", verb, "--user", "$appUser", pkg, PLAY_AUDIO) + listOfNotNull(mode))

    /**
     * Grants [permission] to the app the helper serves; see [GrantSpec] for what is allowed.
     * The grant is read back, so a command that reports success but changes nothing still fails.
     */
    fun grantSelf(permission: String?): Int =
        if (!GrantSpec.isAllowed(permission)) {
            Log.w(TAG, "grantSelf refused: $permission is not grantable by the helper")
            GrantResult.NOT_ALLOWED
        } else {
            grant(checkNotNull(permission))
        }

    private fun grant(permission: String): Int {
        if (!holds(permission)) {
            commands.run("pm", "grant", "--user", "$appUser", appPackage, permission)
        }
        return if (holds(permission)) {
            Log.i(TAG, "$appPackage holds $permission")
            GrantResult.GRANTED
        } else {
            Log.w(TAG, "$appPackage still does not hold $permission")
            GrantResult.FAILED
        }
    }

    private fun holds(permission: String): Boolean =
        context.packageManager.checkPermission(permission, appPackage) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "PhoneAgentHelper"
        const val PLAY_AUDIO = "PLAY_AUDIO"

        /** The mode a mute writes. */
        const val MUTED = "ignore"
    }
}

/** What one mute or unmute did to the `PLAY_AUDIO` app-op, as read back after the command. */
internal enum class MuteOutcome {
    /** The mode read back is the one written (or, for an unmute, there was nothing to restore). */
    DONE,

    /**
     * Nothing changed and the helper knows why: the package or the ledger refused it, or the
     * command failed and the mode read back is the one before.
     */
    NOT_DONE,

    /**
     * The command reported success, but the mode read back is still the one before: the system
     * dropped the write (a vivo phone does so for the shell user's `PLAY_AUDIO` writes).
     */
    IGNORED,

    /** The mode could not be read back, or it is neither the one written nor the one before. */
    UNCERTAIN,
}
