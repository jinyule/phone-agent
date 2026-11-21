package dev.phoneagent.core.replay

import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.SessionLog
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.writeText

/** The commit [pulledFixture] puts in `live.json`: a full commit, of no clone. */
const val PULLED_COMMIT: String = "0123456789abcdef0123456789abcdef01234567"

/** What the convention finds for [pulledFixture] when `core/src/main` is the same: the build imported. */
val SAME_BUILD: LiveBuild = LiveBuild(PULLED_COMMIT, 0)

/**
 * [fixture] as a session pulled from a phone, in a new directory under [parent], for the live
 * import's tests: its log as the phone writes it, with concrete ids and each `{{fromRequest:…}}`
 * template of a reply resolved against the request before it ([RequestTemplates]), changed by
 * [session]; its blobs; and a `live.json` with its scenario's settings and [PULLED_COMMIT],
 * changed by [manifest], as [LiveManifest.encode] writes it, then changed by [manifestText].
 */
fun pulledFixture(
    parent: Path,
    fixture: Path,
    manifest: (LiveManifest) -> LiveManifest = { it },
    manifestText: (String) -> String = { it },
    session: (String) -> String = { it },
): Path {
    val dir = Files.createTempDirectory(parent, "pulled-${fixture.name}-")
    val loaded = ReplayFiles.load(fixture)
    val scenario = loaded.scenario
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
    dir.resolve(ReplayFiles.SESSION).writeText(session(FixtureTexts.canonical(resolved(loaded))))
    val blobs = fixture.resolve(ReplayFiles.BLOBS)
    if (blobs.isDirectory()) {
        val into = Files.createDirectory(dir.resolve(ReplayFiles.BLOBS))
        Files.list(blobs).use { it.toList() }.forEach { Files.copy(it, into.resolve(it.name)) }
    }
    return dir
}

/** [fixture]'s log with each reply's templates resolved against the last request sent before it. */
private fun resolved(fixture: SessionFixture): SessionLog {
    val records =
        fixture.log.records.map { record ->
            val event = record.event
            if (event is AssistantMessage) {
                val parts =
                    event.parts.map { part ->
                        if (part is Part.ToolCall && RequestTemplates.holdsTemplate(part.argsJson)) {
                            val request = fixture.requests.last { it.logSeq < record.seq }.request
                            part.copy(argsJson = RequestTemplates.resolve(part.argsJson, request, "seq ${record.seq}"))
                        } else {
                            part
                        }
                    }
                record.copy(event = event.copy(parts = parts))
            } else {
                record
            }
        }
    return fixture.log.copy(records = records)
}
