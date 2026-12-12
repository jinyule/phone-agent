package dev.phoneagent.eval.device

import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.EVAL_FILES_DIR
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.OWN_PACKAGE
import dev.phoneagent.eval.task.SettingKey
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The device side of a batch, around its tasks' [TaskDevice]s: the preparation, the checks before
 * each task, and the teardown that puts back what the preparation changed. A device that is not as
 * a step needs is a [DeviceStateException]: the batch does not start, or stops.
 *
 * @param pause waits between two looks at a state the device reaches by itself (the accessibility
 *   service bound or unbound, the launcher focused).
 */
internal class BatchDevice(
    private val adb: Adb,
    private val profile: DeviceProfile,
    private val pause: () -> Unit = { Thread.sleep(PAUSE_MS) },
) {
    /**
     * Checks the device is [profile]'s before anything is changed: every package of its roles and
     * its launcher installed, its SDK, and this app's accessibility service not listed as crashed
     * (a crashed service sees no window, and turning it on again does not mend it).
     */
    fun checkProfile() {
        val installed = installedPackages(adb.text(ListPackages))
        val missing = (profile.apps.values + profile.launcher).filterNot { it in installed }.sorted()
        if (missing.isNotEmpty()) refuse("the device lacks the packages $missing of the profile ${profile.id}")
        val sdk = propertyValue(adb.text(Getprop(SDK_PROPERTY)))
        if (sdk != profile.sdk.toString()) refuse("the device's SDK is $sdk, not ${profile.sdk} as ${profile.id} says")
        if (accessibility(adb).crashed) refuse(CRASHED)
    }

    /**
     * Installs [apk], replacing the app's build, and checks the device holds it: the APK installed
     * has [sha256], the SHA-256 of [apk]. Once a batch, before the service is turned on.
     */
    fun install(
        apk: Path,
        sha256: String,
    ) {
        val output = adb.text(Install(apk))
        val installed = output.lineSequence().any { it.trim() == INSTALLED }
        if (!installed) throw AdbException("adb install printed no $INSTALLED")
        val held = sha256Sum(adb.text(Sha256Sum(installedApk(adb.text(OwnApkPath)))))
        if (held != sha256) refuse("the installed APK's SHA-256 is $held, not $sha256 as $apk's")
    }

    /**
     * What [prepare] changes, as it is now: what [tearDown] puts back. Read before [prepare] starts,
     * so a preparation that fails halfway is put back too.
     */
    fun originals(): Originals = Originals(PREPARED_SETTINGS.associateWith { settingValue(adb.text(SettingsGet(it))) })

    /**
     * Prepares the device for the batch's tasks: the animations off, the device awake while plugged
     * in, this app's accessibility service on and bound, the [ports] mapped, and the device awake,
     * unlocked and at home. Each change goes into [done] before it is made, so a preparation that
     * fails halfway, or a teardown that begins while a command is in flight, finds in [done] what
     * [tearDown] has to undo. A port that is mapped already, by anyone, is refused rather than taken
     * over, so the teardown removes only the mappings this batch made; [mappings] is told of each
     * mapping before it is made, to keep it. A mapping whose command adb ran and that failed (an exit
     * code) was not made: it is taken out of [done], and [mappings] told. One whose result is not
     * known (adb did not end in time, or could not run) may have been: it stays, noted as unsure, and
     * the teardown removes it only where it is listed as this batch made it.
     */
    fun prepare(
        ports: BatchPorts,
        done: Prepared,
        mappings: Mappings = NO_MAPPINGS,
    ) {
        for (key in ANIMATIONS) put(adb, done, key, NO_ANIMATION)
        put(adb, done, STAY_ON, STAY_ON_ALWAYS)
        done.settings += listOf(ENABLED_SERVICES, ACCESSIBILITY_ENABLED)
        serviceOn()
        val reversed = mappedPorts(adb.text(ReverseList))
        for (port in ports.reversed) {
            if (port in reversed) refuse("the device's port $port is reversed already, by another batch or tool")
            val mapping = PortMapping(PortMapping.Direction.REVERSE, port)
            mappings.making(mapping)
            done.reversed += port
            map(adb, Reverse(port), mapping, done) {
                done.reversed -= port
                mappings.unmade(mapping)
            }
        }
        if (ports.toolServer in mappedPorts(adb.text(ForwardList))) {
            refuse("the computer's port ${ports.toolServer} is forwarded already, by another batch or tool")
        }
        val forward = PortMapping(PortMapping.Direction.FORWARD, ports.toolServer)
        mappings.making(forward)
        done.forwarded = ports.toolServer
        map(adb, Forward(ports.toolServer), forward, done) {
            done.forwarded = null
            mappings.unmade(forward)
        }
        adb.ok(KeyEvent(Key.WAKEUP))
        adb.ok(DismissKeyguard)
        goHome()
    }

    /**
     * Goes home and waits for the launcher to have the focus: after the tool server's start, which may
     * open this app's page, so the first task starts at home as each task does.
     */
    fun goHome() {
        adb.ok(KeyEvent(Key.HOME))
        awaitFocus()
    }

    /**
     * Checks the device is as the preparation left it before a task: the service bound and not
     * crashed, the animations off, and the launcher focused once the device is woken and unlocked.
     */
    fun checkBeforeTask() {
        val service = accessibility(adb)
        if (service.crashed) refuse(CRASHED)
        if (!service.bound) refuse("this app's accessibility service is not bound")
        for (key in ANIMATIONS) {
            val value = settingValue(adb.text(SettingsGet(key)))
            if (value != NO_ANIMATION) refuse("$key is $value, not $NO_ANIMATION")
        }
        adb.ok(KeyEvent(Key.WAKEUP))
        adb.ok(DismissKeyguard)
        awaitFocus()
    }

    /**
     * Undoes what [done] says the preparation changed, as [originals] found it, and returns the
     * problems; a step that fails is reported and the rest still run: the ports it mapped unmapped;
     * this app's service off and unbound (when the preparation did not get to turning it on, it
     * must be unbound already), and only then the app cleared, which deletes its saved key and logs
     * (pulled before), since clearing it while bound leaves the service crashed; the settings it
     * put put back as [originals] has them; no helper process left, unless not to look for one
     * ([helper] `false`).
     */
    fun tearDown(
        done: Prepared,
        originals: Originals,
        helper: Boolean = true,
    ): List<String> {
        val problems = mutableListOf<String>()

        fun attempt(
            what: String,
            step: () -> Unit,
        ): Boolean {
            val failure = deviceFailure(step) ?: return true
            problems += "$what: $failure"
            return false
        }
        for (port in done.reversed) {
            attempt("removing the reverse of $port") {
                unmap(adb, PortMapping(PortMapping.Direction.REVERSE, port), ReverseRemove(port), done)
            }
        }
        done.forwarded?.let { port ->
            attempt("removing the forward of $port") {
                unmap(adb, PortMapping(PortMapping.Direction.FORWARD, port), ForwardRemove(port), done)
            }
        }
        val unbound =
            if (ENABLED_SERVICES in done.settings) {
                attempt("turning this app's accessibility service off") { serviceOff() }
            } else {
                attempt(
                    "reading this app's accessibility service",
                ) { if (accessibility(adb).bound) refuse(STILL_BOUND) }
            }
        if (unbound) {
            attempt("clearing $OWN_PACKAGE") { adb.ok(ClearOwnApp) }
        } else {
            problems += "$OWN_PACKAGE is not cleared, as its accessibility service may still be bound"
        }
        for ((key, value) in originals.values.filterKeys { it in done.settings }) {
            attempt("putting back $key") { adb.ok(if (value == null) SettingsDelete(key) else SettingsPut(key, value)) }
        }
        if (helper) {
            attempt("looking for a helper process") {
                if (adb.run(PidofHelper).exitCode == 0) problems += "a helper process of $OWN_PACKAGE is left"
            }
        }
        return problems
    }

    private fun serviceOn() {
        val now = settingValue(adb.text(SettingsGet(ENABLED_SERVICES)))
        val services = enabledServices(now)
        if (SERVICE !in services) adb.ok(SettingsPut(ENABLED_SERVICES, (services + SERVICE).joinToString(SEPARATOR)))
        adb.ok(SettingsPut(ACCESSIBILITY_ENABLED, "1"))
        await("this app's accessibility service is not bound") {
            val service = accessibility(adb)
            if (service.crashed) refuse(CRASHED)
            service.bound
        }
    }

    private fun serviceOff() {
        val others = enabledServices(settingValue(adb.text(SettingsGet(ENABLED_SERVICES)))) - SERVICE
        val put =
            if (others.isEmpty()) {
                SettingsDelete(
                    ENABLED_SERVICES,
                )
            } else {
                SettingsPut(ENABLED_SERVICES, others.joinToString(SEPARATOR))
            }
        adb.ok(put)
        await(STILL_BOUND) { !accessibility(adb).bound }
    }

    private fun awaitFocus() =
        await("the launcher ${profile.launcher} does not have the focus") {
            focusedPackage(adb.text(DumpsysWindowFocus)) == profile.launcher
        }

    private fun await(
        problem: String,
        reached: () -> Boolean,
    ) {
        for (look in 1..LOOKS) {
            if (reached()) return
            if (look < LOOKS) pause()
        }
        refuse(problem)
    }
}

/**
 * Makes [mapping] by [command], noted in [done] as unsure while the command runs; a command adb
 * ran that failed did not make it: [unmade] takes back what was noted of it, and it fails. One
 * whose result is not known fails with the mapping left noted as unsure.
 */
private fun map(
    adb: Adb,
    command: AdbCommand,
    mapping: PortMapping,
    done: Prepared,
    unmade: () -> Unit,
) {
    done.unsure += mapping
    val output = adb.run(command)
    done.unsure -= mapping
    if (output.exitCode != 0) {
        unmade()
        throw AdbException("${command.line} exited ${output.exitCode}: ${output.error}")
    }
}

/**
 * Removes [mapping] by [remove]; one [done] notes as unsure only where it is listed as made (one
 * not listed was not made, or is gone; one listed otherwise may be another tool's, and is left
 * as a problem).
 */
private fun unmap(
    adb: Adb,
    mapping: PortMapping,
    remove: AdbCommand,
    done: Prepared,
) {
    val listed =
        mapping !in done.unsure ||
            (
                stillMapped(adb, mapping, done.serial)
                    ?: refuse("${mapping.what} is mapped otherwise than this batch may have made it: left as it is")
            )
    if (listed) adb.ok(remove)
}

/** Puts [value] into [key] over [adb], noting it in [done] first. */
private fun put(
    adb: Adb,
    done: Prepared,
    key: SettingKey,
    value: String,
) {
    done.settings += key
    adb.ok(SettingsPut(key, value))
}

/**
 * Puts back what a batch on [device] (over [adb], the device [serial]) changed and did not tear
 * down, [left] holding each setting as that batch found it and the port [mappings] it made, and
 * returns the problems; a step that fails is reported and the rest still run. As
 * [BatchDevice.tearDown] with every setting of [left] put (this app's accessibility service among
 * them turned off first, and the app cleared once it is unbound), without looking for a helper
 * process, and with those of [mappings] removed that are still listed as that batch made them (the
 * port reaching the same port, and a forward on [serial]); one listed otherwise may be another tool's,
 * so it is left as it is and is a problem; one not listed is gone. Then the test contacts and the
 * files in [EVAL_FILES_DIR] a run may have left are deleted.
 */
internal fun restoreLeft(
    adb: Adb,
    device: BatchDevice,
    left: Originals,
    mappings: List<PortMapping> = emptyList(),
    serial: String = "",
): List<String> {
    val done = Prepared().apply { settings += left.values.keys }
    val problems = mutableListOf<String>()
    for (mapping in mappings) {
        var still: Boolean? = false
        val unlisted = deviceFailure { still = stillMapped(adb, mapping, serial) }
        when {
            unlisted != null -> {
                problems += "listing ${mapping.what}: $unlisted"
            }

            still == null -> {
                problems +=
                    "${mapping.what} is mapped otherwise than the last batch made it: left as it is"
            }

            still == true && mapping.direction == PortMapping.Direction.REVERSE -> {
                done.reversed += mapping.port
            }

            still == true -> {
                done.forwarded = mapping.port
            }
        }
    }
    problems += device.tearDown(done, left, helper = false)
    deviceFailure { Contacts(adb).deleteTests() }?.let { problems += "deleting the test contacts: $it" }
    deviceFailure { for (name in fileNames(adb.run(Ls))) adb.ok(Rm(name)) }
        ?.let { problems += "deleting the files in $EVAL_FILES_DIR: $it" }
    return problems
}

/** The state of this app's accessibility service, as [adb] reads it now. */
private fun accessibility(adb: Adb): ServiceState = serviceState(adb.text(DumpsysAccessibility))

/**
 * The local ports a batch maps: [reversed] the phone's to the PC's (the gateway, the fake server),
 * [toolServer] the PC's to the phone's.
 */
internal data class BatchPorts(
    val reversed: List<Int>,
    val toolServer: Int,
)

/**
 * What [BatchDevice.prepare] changed so far on the device [serial], filled in as it goes: the
 * [settings] it put, or was putting when it failed (this app's accessibility service is on once the
 * enabled services are among them), the ports it [reversed], and the tool server's port once
 * [forwarded]; of these mappings, those that may not have been made ([unsure]: their command is
 * running, or its result is not known). One batch's; safe to read from another thread while it is
 * filled in (the shutdown hook's teardown), each part on its own.
 */
internal class Prepared(
    val serial: String = "",
) {
    val settings: MutableSet<SettingKey> = ConcurrentHashMap.newKeySet()
    val reversed: MutableList<Int> = CopyOnWriteArrayList()
    val unsure: MutableSet<PortMapping> = ConcurrentHashMap.newKeySet()

    @Volatile
    var forwarded: Int? = null
}

/** Told of the port mappings a preparation makes ([BatchDevice.prepare]), to keep them. */
internal interface Mappings {
    /** [mapping] is about to be made. */
    fun making(mapping: PortMapping)

    /** [mapping]'s command failed: it was not made. */
    fun unmade(mapping: PortMapping)
}

/** Keeps no mapping. */
internal val NO_MAPPINGS: Mappings =
    object : Mappings {
        override fun making(mapping: PortMapping) = Unit

        override fun unmade(mapping: PortMapping) = Unit
    }

/** What the preparation changed, as it found it: each setting's value, `null` for unset. */
internal data class Originals(
    val values: Map<SettingKey, String?>,
)

private fun refuse(problem: String): Nothing = throw DeviceStateException(problem)

/**
 * What [step] failed with as a device step fails ([AdbException], [DeviceStateException]), on one
 * line, or `null` once it ran.
 */
internal fun deviceFailure(step: () -> Unit): String? {
    val message =
        try {
            step()
            null
        } catch (failure: AdbException) {
            // The caller reports it, and goes on or stops: what the step left is not undone.
            failure.message.orEmpty()
        } catch (failure: DeviceStateException) {
            // As above: the device did not get where the step waits for.
            failure.message.orEmpty()
        }
    return message?.let(::oneLine)
}

/** [text] on one line, each control character a space, as a run's reason must be; never blank. */
internal fun oneLine(text: String): String =
    text
        .map { if (it.isISOControl()) ' ' else it }
        .joinToString("")
        .trim()
        .ifEmpty { "no message" }

/** The services `enabled_accessibility_services` lists (`null` for unset), in order. */
private fun enabledServices(value: String?): List<String> = value.orEmpty().split(SEPARATOR).filter { it.isNotEmpty() }

private val ANIMATIONS =
    listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
        .map { SettingKey(Namespace.GLOBAL, it) }
private val STAY_ON = SettingKey(Namespace.GLOBAL, "stay_on_while_plugged_in")
private val ENABLED_SERVICES = SettingKey(Namespace.SECURE, "enabled_accessibility_services")
private val ACCESSIBILITY_ENABLED = SettingKey(Namespace.SECURE, "accessibility_enabled")

/** The settings the preparation changes, and [BatchDevice.originals] reads first. */
internal val PREPARED_SETTINGS: Set<SettingKey> =
    (ANIMATIONS + STAY_ON + ENABLED_SERVICES + ACCESSIBILITY_ENABLED)
        .toSet()
private const val NO_ANIMATION = "0"
private const val SEPARATOR = ":"

// AC, USB and wireless charging: the screen stays on while a task runs.
private const val STAY_ON_ALWAYS = "7"
private const val SERVICE = "$OWN_PACKAGE/$OWN_PACKAGE.app.service.AgentAccessibilityService"
private const val SDK_PROPERTY = "ro.build.version.sdk"
private const val INSTALLED = "Success"
private const val STILL_BOUND = "this app's accessibility service is still bound"
private const val CRASHED =
    "this app's accessibility service is listed as crashed: turn it off, wait until it is neither bound " +
        "nor crashed, and run again"
private const val LOOKS = 40
private const val PAUSE_MS = 250L
