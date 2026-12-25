package dev.phoneagent.eval.harness

import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ReasoningLevel
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.DumpsysPackage
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.WmDensity
import dev.phoneagent.eval.device.WmSize
import dev.phoneagent.eval.device.displayDensity
import dev.phoneagent.eval.device.displaySize
import dev.phoneagent.eval.device.isEmulator
import dev.phoneagent.eval.device.ok
import dev.phoneagent.eval.device.packageVersion
import dev.phoneagent.eval.device.propertyValue
import dev.phoneagent.eval.device.text
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.Pool
import dev.phoneagent.eval.task.Task
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/**
 * `live.json`, which core's live import (engineering-baseline §3.2) needs beside a phone's log to
 * make a replay fixture of it: what the log does not say of the run. Its layout is the import's own
 * and is compared byte for byte ([encode]); the same sample file pins it here and in core's tests.
 *
 * @property description what a fixture of the run shows; whoever imports it says it better.
 * @property commit the full commit the phone's APK was built from.
 * @property capabilities what the phone's model was set up with ([PhoneModelConfig]).
 */
@Serializable
internal data class ImportManifest(
    val format: Int,
    val pool: Pool,
    val mode: RunMode,
    val emulator: Boolean,
    val description: String,
    val commit: String,
    val capabilities: ModelCapabilities,
    val assembly: ImportAssembly,
    val device: ImportDevice,
) {
    companion object {
        /** The layout version the import reads. */
        const val FORMAT: Int = 1

        private val json =
            Json {
                prettyPrint = true
                encodeDefaults = true
            }

        /** The text of [manifest] as `live.json`. */
        fun encode(manifest: ImportManifest): String =
            json.encodeToString(serializer<ImportManifest>(), manifest) + "\n"
    }
}

/** The product's settings of a run: the app's own names, everything else as the product has it. */
@Serializable
internal data class ImportAssembly(
    val ownPackages: Set<String> = OWN_PACKAGES,
    val ownLabels: Set<String> = OWN_LABELS,
    val tuning: Map<String, Int> = emptyMap(),
    val maxOutputTokens: Int? = null,
    val reasoning: ReasoningLevel? = null,
)

/**
 * The device a run was on, with the versions of the task's apps ([packages]) and what the app's
 * tools list ([apps]).
 */
@Serializable
internal data class ImportDevice(
    val surface: SurfaceRef,
    val widthPx: Int?,
    val heightPx: Int?,
    val densityDpi: Int?,
    val build: String?,
    val sdk: Int?,
    val packages: Map<String, String>,
    val apps: List<AppEntry>,
)

/**
 * Makes the [ImportManifest] of mode B runs on the device [adb] reaches, of [profile], whose app was
 * built from [commit] and whose model has [capabilities]. A real phone gets none: the installed apps
 * would be its owner's, and the import refuses it anyway.
 */
internal class ImportManifests(
    private val adb: Adb,
    private val profile: DeviceProfile,
    private val commit: String,
    private val capabilities: ModelCapabilities,
) {
    /**
     * `live.json` for the run of [task] whose phone log is [log], `null` on a real phone; fails as a
     * device step does.
     */
    fun of(
        task: Task,
        log: SessionLog,
    ): String? {
        if (!isEmulator(adb)) return null
        val manifest =
            ImportManifest(
                format = ImportManifest.FORMAT,
                pool = task.pool,
                mode = RunMode.B,
                emulator = true,
                description = "${task.id} (${task.category.name.lowercase()}) on ${profile.id}",
                commit = commit,
                capabilities = capabilities,
                assembly = ImportAssembly(),
                device = device(task, log),
            )
        return ImportManifest.encode(manifest)
    }

    private fun device(
        task: Task,
        log: SessionLog,
    ): ImportDevice {
        val size = displaySize(adb.text(WmSize))
        val packages = task.apps.map(profile::packageOf).sorted()
        return ImportDevice(
            surface =
                log.records
                    .firstNotNullOfOrNull { it.event as? ScreenObserved }
                    ?.snapshot
                    ?.surface ?: MAIN,
            widthPx = size.first,
            heightPx = size.second,
            densityDpi = displayDensity(adb.text(WmDensity)),
            build = propertyValue(adb.text(Getprop("ro.build.fingerprint"))),
            sdk = propertyValue(adb.text(Getprop("ro.build.version.sdk")))?.toIntOrNull(),
            packages = packages.associateWith { packageVersion(adb.text(DumpsysPackage(it)), it) },
            apps = phoneApps(adb),
        )
    }
}

/** Where the phone runs a task that read no screen. */
private val MAIN = SurfaceRef(0, SurfaceKind.MAIN)

/** The app's own package, as the product's policy knows it on a phone. */
internal val OWN_PACKAGES: Set<String> = setOf("dev.phoneagent")

/** The app's name and its accessibility service's, in every language it has, as the product's policy knows them. */
internal val OWN_LABELS: Set<String> = setOf("PhoneAgent", "PhoneAgent screen control", "PhoneAgent 屏幕控制")
