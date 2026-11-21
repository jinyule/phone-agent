package dev.phoneagent.core.replay

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The commit [pulledFixture] puts in `live.json`: a full commit, of no clone. */
const val PULLED_COMMIT: String = "0123456789abcdef0123456789abcdef01234567"

/** What the convention finds for [pulledFixture] when `core/src/main` is the same: the build imported. */
val SAME_BUILD: LiveBuild = LiveBuild(PULLED_COMMIT, 0)

/**
 * [fixture] as a session pulled from a phone, in a new directory under [parent], for the live
 * import's tests: its log with concrete ids, changed by [session]; its blobs; and a `live.json`
 * with its scenario's settings and [PULLED_COMMIT], changed by [manifest], as
 * [LiveManifest.encode] writes it, then changed by [manifestText].
 */
fun pulledFixture(
    parent: Path,
    fixture: Path,
    manifest: (LiveManifest) -> LiveManifest = { it },
    manifestText: (String) -> String = { it },
    session: (String) -> String = { it },
): Path {
    val dir = Files.createTempDirectory(parent, "pulled-${fixture.name}-")
    val scenario = ReplayFiles.scenario(fixture.resolve(ReplayFiles.SCENARIO).readText())
    val live =
        LiveManifest(
            LiveManifest.FORMAT,
            LivePool.TUNING,
            LiveMode.B,
            emulator = true,
            scenario.description,
            PULLED_COMMIT,
            scenario.model.capabilities,
            scenario.assembly,
            scenario.device,
        )
    dir.resolve(LiveLogSource.MANIFEST).writeText(manifestText(LiveManifest.encode(manifest(live))))
    val log = Tokens.materializeSession(fixture.resolve(ReplayFiles.SESSION).readText())
    dir.resolve(ReplayFiles.SESSION).writeText(session(log))
    val blobs = fixture.resolve(ReplayFiles.BLOBS)
    if (blobs.isDirectory()) {
        val into = Files.createDirectory(dir.resolve(ReplayFiles.BLOBS))
        Files.list(blobs).use { it.toList() }.forEach { Files.copy(it, into.resolve(it.name)) }
    }
    return dir
}
