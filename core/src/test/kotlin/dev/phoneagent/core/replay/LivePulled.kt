package dev.phoneagent.core.replay

import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** The commit [pulledFixture] puts in `live.json`: a full commit, of no clone. */
const val PULLED_COMMIT: String = "0123456789abcdef0123456789abcdef01234567"

/**
 * What the convention finds for [pulledFixture] when `core/src/main` and the files the app's owners
 * come from are the same: the build imported.
 */
val SAME_BUILD: LiveBuild = LiveBuild(PULLED_COMMIT, 0, 0)

/**
 * [fixture] as a session pulled from a phone, in a new directory under [parent], for the live
 * import's tests: its log as the phone writes it, with concrete ids and each `{{fromRequest:…}}`
 * template of a reply resolved against the request before it ([RequestTemplates]), changed by
 * [session]; its blobs as the images a phone captures ([pulledFrame]: an authored frame is two
 * bytes of text, which the import refuses as an image), the log naming them; and a `live.json`
 * with its scenario's settings, the owners a phone judged with ([onPhone]) and [PULLED_COMMIT],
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
            onPhone(scenario.assembly),
            scenario.device,
        )
    dir.resolve(LiveLogSource.MANIFEST).writeText(manifestText(LiveManifest.encode(manifest(live))))
    var log = FixtureTexts.canonical(resolved(loaded))
    val blobs = fixture.resolve(ReplayFiles.BLOBS)
    if (blobs.isDirectory()) {
        val into = Files.createDirectory(dir.resolve(ReplayFiles.BLOBS))
        for (blob in Files.list(blobs).use { it.toList() }) {
            val frame = pulledFrame(blob.readBytes())
            val name = ReplayFiles.sha256(frame)
            into.resolve(name).writeBytes(frame)
            log = log.replace(blob.name, name)
        }
    }
    dir.resolve(ReplayFiles.SESSION).writeText(session(log))
    return dir
}

/**
 * [assembly] with the owners the phone's product built from this checkout judges with
 * ([PRODUCT_OWN_PACKAGES], [PRODUCT_OWN_LABELS]), as a phone's `live.json` must name them; an
 * authored scenario may name others.
 */
fun onPhone(assembly: Assembly): Assembly =
    assembly.copy(ownPackages = PRODUCT_OWN_PACKAGES, ownLabels = PRODUCT_OWN_LABELS)

/**
 * The frame a phone would have captured for an authored fixture's frame [bytes] ([pulledFixture]):
 * a 2×2 PNG (the size the authored frames declare), its pixels coloured by the SHA-256 of [bytes],
 * so frames that differ stay apart. Every frame of the authored fixtures is `image/png`.
 */
fun pulledFrame(bytes: ByteArray): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
    for (pixel in 0 until 4) {
        val rgb = (0 until 3).fold(0) { colour, i -> (colour shl 8) or (digest[pixel * 3 + i].toInt() and 0xff) }
        image.setRGB(pixel % 2, pixel / 2, rgb)
    }
    val out = ByteArrayOutputStream()
    check(ImageIO.write(image, "png", out)) { "no PNG writer" }
    return out.toByteArray()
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
