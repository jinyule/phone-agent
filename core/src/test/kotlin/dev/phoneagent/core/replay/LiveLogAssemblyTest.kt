package dev.phoneagent.core.replay

import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.session.PolicyRulesRecorded
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A live import judges the screens nobody judged with `live.json`'s assembly, so it refuses an
 * assembly that is not the one the phone ran with, before the session runs and anything is
 * staged: own packages or own labels that are not the app's as this checkout gives them (the
 * phone's product always judges with those, and its log does not say them), a phone's build whose
 * files those come from are not this checkout's, a tuning that is not the one each `policy/rules`
 * of the log says, or a log with no `policy/rules`. Each of those would import a screen the phone
 * withholds. The refusals are fixed reasons, never the values.
 */
@Timeout(300)
class LiveLogAssemblyTest {
    @TempDir
    lateinit var temp: Path

    private fun gitleaks(): Path {
        val script = temp.resolve("gitleaks")
        if (!script.exists()) {
            script.writeText("#!/bin/sh\nexit 0\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    /** [scenario] recorded on the JVM as an authored fixture. */
    private fun authored(scenario: AuthoredScenario): Path {
        val fixture = temp.resolve("authored").resolve(scenario.name)
        runTest { SessionRecorder.record(this, scenario, fixture, temp.resolve("authored-work"), gitleaks()) }
        return fixture
    }

    /** The seq of the one record of [fixture]'s log that keeps [screen], read again and never judged. */
    private fun kept(
        fixture: Path,
        screen: ScreenSnapshot,
    ): Long {
        val records =
            SessionCodec()
                .read(
                    Tokens.materializeSession(fixture.resolve(ReplayFiles.SESSION).readText()).toByteArray(),
                ).records
        assertTrue(screen.id !in ScreenReads.judged(records), "nobody judged ${screen.id.value}")
        return records.single { (it.event as? ScreenObserved)?.snapshot?.id == screen.id }.seq
    }

    /**
     * [dir] imported as [name] with what the convention found, [build], the way record mode does it
     * (load, then record into a work directory under [temp]): its refusal, [LOADED_NOT_INSTALLED]
     * or [INSTALLED]; and whether anything was staged for it.
     */
    private fun imported(
        dir: Path,
        name: String,
        build: LiveBuild = SAME_BUILD,
    ): Pair<String, Boolean> {
        val work = temp.resolve("live-work")
        val source =
            try {
                LiveLogSource.load(dir, name, KEYS, build, unclassified = emptyList())
            } catch (refused: IllegalArgumentException) {
                // What the cell checks.
                return refused.message.orEmpty() to work.resolve(name).exists()
            }
        val recorded =
            runCatching { runTest { SessionRecorder.record(this, source, temp.resolve(name), work, gitleaks()) } }
        return (if (recorded.isSuccess) INSTALLED else LOADED_NOT_INSTALLED) to work.resolve(name).exists()
    }

    @Test
    fun `a live json not of the run is refused before anything is staged, the run's own judges as the phone`() {
        val app = authored(recheckOn("recheck-own-app", OWN_APP))
        val label = authored(recheckOn("recheck-own-label", OWN_LABEL))
        val crowded = authored(recheckOn("recheck-crowded", CROWDED, Assembly(tuning = mapOf(MAX_ELEMENTS to 50))))
        val chats = authored(recheckOn("recheck-chats", CHATS))
        // No screen nobody judged: what the assembly is checked for is not the judgment.
        val tap = SnapshotMode.fixtures.resolve("observe-tap")
        assertEquals(emptyList<Any>(), ScreenReads.unjudged(observeTap()))
        val gated = { fixture: Path, screen: ScreenSnapshot ->
            "${LiveLogSource.NOT_IMPORTED}: seq ${kept(fixture, screen)}: $GATED" to false
        }
        val unbound = { reason: String -> "${LiveLogSource.NOT_IMPORTED}: $reason" to false }
        val assembly = { change: (Assembly) -> Assembly ->
            { live: LiveManifest -> live.copy(assembly = change(live.assembly)) }
        }
        val cells =
            mapOf(
                "the phone's assembly, the app's own page" to (pulledFixture(temp, app) to gated(app, OWN_APP)),
                "the phone's assembly, the app's settings page named in Chinese" to
                    (pulledFixture(temp, label) to gated(label, OWN_LABEL)),
                "the phone's assembly, a screen of more elements than its tuning reads" to
                    (pulledFixture(temp, crowded) to gated(crowded, CROWDED)),
                "the phone's assembly, its tuning spelled out field by field" to (
                    pulledFixture(
                        temp,
                        crowded,
                        assembly { it.copy(tuning = PolicyPins.values(PolicyPins.tuning(it.tuning))) },
                    ) to gated(crowded, CROWDED)
                ),
                "the phone's assembly, a chat it shows" to (pulledFixture(temp, chats) to (INSTALLED to true)),
                "a package that is not the app's" to (
                    pulledFixture(temp, app, assembly { it.copy(ownPackages = setOf("com.example.synthetic")) }) to
                        unbound(PACKAGES)
                ),
                "the app's labels but the Chinese one" to (
                    pulledFixture(temp, label, assembly { it.copy(ownLabels = PRODUCT_OWN_LABELS - ZH_LABEL) }) to
                        unbound(LABELS)
                ),
                "a looser tuning than the log's policy/rules" to
                    (
                        pulledFixture(temp, crowded, assembly { it.copy(tuning = emptyMap()) }) to
                            unbound("seq 2: $TUNING")
                    ),
                "no screen nobody judged, the app's labels but the Chinese one" to (
                    pulledFixture(temp, tap, assembly { it.copy(ownLabels = PRODUCT_OWN_LABELS - ZH_LABEL) }) to
                        unbound(LABELS)
                ),
                "no screen nobody judged, a looser tuning than the log's policy/rules" to (
                    pulledFixture(temp, tap, assembly { it.copy(tuning = mapOf(MAX_ELEMENTS to 10_000)) }) to
                        unbound("seq 2: $TUNING")
                ),
            )
        val got = cells.mapValues { (cell, input) -> imported(input.first, "import-${cells.keys.indexOf(cell)}") }
        assertEquals(cells.mapValues { it.value.second }, got)
        got.values.forEach { (refusal, _) -> assertFalse(MARKER in refusal || "com.example" in refusal, refusal) }
    }

    @Test
    fun `the app's names changed since the phone's build are refused before anything is staged`() {
        // The phone judged with the names of its build; the import would judge with this checkout's.
        val drifted = authored(recheckOn("recheck-drifted", DRIFTED))
        val reason = { changed: Int ->
            "the app's own packages or labels may have changed since live.json's commit (changed files they " +
                "come from: $changed): the screens nobody judged would be judged with this checkout's, not the " +
                "phone's: import in a checkout of live.json's commit"
        }
        val phonesLabels = { live: LiveManifest ->
            live.copy(assembly = live.assembly.copy(ownLabels = PRODUCT_OWN_LABELS - ZH_LABEL + PHONE_LABEL))
        }
        val cells =
            mapOf(
                "no file they come from changed: this checkout's names do not withhold the phone's page" to
                    ((pulledFixture(temp, drifted) to SAME_BUILD) to (INSTALLED to true)),
                "only the Chinese accessibility label changed" to
                    (
                        (pulledFixture(temp, drifted) to LiveBuild(PULLED_COMMIT, 0, 1)) to
                            ("${LiveLogSource.NOT_IMPORTED}: ${reason(1)}" to false)
                    ),
                "the label and the constants core's tests take for it changed" to
                    (
                        (pulledFixture(temp, drifted) to LiveBuild(PULLED_COMMIT, 0, 2)) to
                            ("${LiveLogSource.NOT_IMPORTED}: ${reason(2)}" to false)
                    ),
                "a file they come from not in the checkout" to
                    (
                        (pulledFixture(temp, drifted) to LiveBuild(PULLED_COMMIT, 0, null)) to
                            (
                                "${LiveLogSource.NOT_IMPORTED}: the files the app's own packages and labels come " +
                                    "from are not all in this checkout: the names the phone judged with cannot be " +
                                    "compared with it" to false
                            )
                    ),
                "live.json naming the phone's labels" to
                    (
                        (pulledFixture(temp, drifted, phonesLabels) to LiveBuild(PULLED_COMMIT, 0, 1)) to
                            (
                                "${LiveLogSource.NOT_IMPORTED}: $LABELS; ${reason(1)}; " +
                                    "seq ${kept(drifted, DRIFTED)}: $GATED" to false
                            )
                    ),
            )
        val got =
            cells.mapValues { (cell, input) ->
                val name = "drifted-${cells.keys.indexOf(cell)}"
                imported(input.first.first, name, input.first.second).also { (refusal, _) ->
                    val installed = temp.resolve(name).exists()
                    assertEquals(refusal == INSTALLED, installed, "$cell: installed only when recorded")
                }
            }
        assertEquals(cells.mapValues { it.value.second }, got)
        got.values.forEach { (refusal, _) -> assertFalse(MARKER in refusal || PHONE_LABEL in refusal, refusal) }
    }

    /** The records of observe-tap, whose one `policy/rules` is seq 2, with [events] appended. */
    private fun observeTap(vararg events: PolicyRulesRecorded): List<SessionRecord> {
        val text =
            SnapshotMode.fixtures
                .resolve("observe-tap")
                .resolve(ReplayFiles.SESSION)
                .readText()
        val records = SessionCodec().read(Tokens.materializeSession(text).toByteArray()).records
        return records + events.mapIndexed { i, event -> SessionRecord(records.size + 1L + i, 0, event) }
    }

    @Test
    fun `an assembly is the run's when its owners are the app's and its tuning that of each policy rules`() {
        val phone = onPhone(Assembly())
        val rules = observeTap().firstNotNullOf { it.event as? PolicyRulesRecorded }
        val looser = PolicyPins.values(PolicyPins.tuning(mapOf(MAX_ELEMENTS to 10_000)))
        val another = rules.copy(tuning = JsonObject(looser.mapValues { (_, value) -> JsonPrimitive(value) }))
        val last = observeTap().size + 1L
        val cells =
            mapOf(
                "the phone's" to ((observeTap() to phone) to emptyList()),
                "the default tuning spelled out" to
                    ((observeTap() to phone.copy(tuning = mapOf(MAX_ELEMENTS to 5_000))) to emptyList()),
                "a run more with the same rules" to ((observeTap(rules) to phone) to emptyList()),
                "a run more with other rules" to ((observeTap(another) to phone) to listOf("seq $last: $TUNING")),
                "the other rules' tuning, which the first run's are not" to
                    (
                        (observeTap(another) to phone.copy(tuning = mapOf(MAX_ELEMENTS to 10_000))) to
                            listOf("seq 2: $TUNING")
                    ),
                "a tuning the rules refuse" to
                    ((observeTap() to phone.copy(tuning = mapOf("noSuchKnob" to 1))) to listOf("seq 2: $TUNING")),
                "no policy/rules" to
                    ((observeTap().filter { it.event !is PolicyRulesRecorded } to phone) to listOf(NO_RULES)),
                "a package more" to
                    (
                        (observeTap() to phone.copy(ownPackages = PRODUCT_OWN_PACKAGES + "dev.phoneagent.debug")) to
                            listOf(PACKAGES)
                    ),
                "a label more" to
                    ((observeTap() to phone.copy(ownLabels = PRODUCT_OWN_LABELS + "手机助理")) to listOf(LABELS)),
                "no label" to ((observeTap() to phone.copy(ownLabels = emptySet())) to listOf(LABELS)),
                "the authored defaults: one label" to ((observeTap() to Assembly()) to listOf(LABELS)),
                "neither owner" to
                    (
                        (observeTap() to Assembly(ownPackages = setOf("a.b"), ownLabels = setOf("A"))) to
                            listOf(PACKAGES, LABELS)
                    ),
            )
        val got = cells.mapValues { (_, cell) -> LiveAssembly.unbound(cell.first.first, cell.first.second) }
        assertEquals(cells.mapValues { it.value.second }, got)
    }

    private companion object {
        val KEYS = listOf("not-a-real-key")

        const val INSTALLED = "loaded, installed"
        const val LOADED_NOT_INSTALLED = "loaded, not installed"
        const val MAX_ELEMENTS = "maxElements"
        const val ZH_LABEL = "PhoneAgent 屏幕控制"

        /** Text of the screens the phone withholds, synthetic. */
        const val MARKER = "本机账号 2719（合成）"

        const val GATED =
            "a screen nobody judged that the screen judgment withholds: the log keeps it in full, and a live " +
                "fixture would keep it too"
        const val PACKAGES = "live.json: assembly ownPackages are not the app's, which the phone judged with"
        const val LABELS = "live.json: assembly ownLabels are not the app's, which the phone judged with"
        const val TUNING = "live.json: assembly tuning is not the log's policy/rules"
        const val NO_RULES = "no policy/rules: the log does not say the tuning the phone judged with"

        /** A page of the app itself, which the phone withholds by its package. */
        val OWN_APP: ScreenSnapshot =
            Screens
                .snapshot(
                    "s14",
                    listOf(el("e1", ElementRole.TEXT, "任务", box(300, 40, 700, 80)), el("e2", ElementRole.TEXT, MARKER)),
                ).copy(pkg = "dev.phoneagent", activity = "dev.phoneagent.app.MainActivity")

        /** The app's page in the system settings, named by its Chinese label only, which the phone withholds. */
        val OWN_LABEL: ScreenSnapshot =
            Screens
                .snapshot(
                    "s14",
                    listOf(
                        el("e1", ElementRole.TEXT, ZH_LABEL, box(300, 40, 700, 80)),
                        el("e2", ElementRole.TEXT, MARKER),
                    ),
                ).copy(pkg = "com.android.settings", activity = "com.android.settings.applications.InstalledAppDetails")

        /** The Chinese accessibility label of a build of the app other than this checkout's, synthetic. */
        const val PHONE_LABEL = "PhoneAgent 屏幕操控"

        /** The app's page in the system settings, named by [PHONE_LABEL], which that build withholds. */
        val DRIFTED: ScreenSnapshot =
            Screens
                .snapshot(
                    "s14",
                    listOf(
                        el("e1", ElementRole.TEXT, PHONE_LABEL, box(300, 40, 700, 80)),
                        el("e2", ElementRole.TEXT, MARKER),
                    ),
                ).copy(pkg = "com.android.settings", activity = "com.android.settings.applications.InstalledAppDetails")

        /** A screen of 51 elements, more than a tuning of maxElements 50 reads. */
        val CROWDED: ScreenSnapshot =
            Screens.snapshot("s14", (1..51).map { el("e$it", ElementRole.TEXT, if (it == 1) MARKER else "行$it") })

        /** A list of chats in WeChat, which the phone shows. */
        val CHATS: ScreenSnapshot =
            Screens.snapshot(
                "s14",
                listOf(el("e1", ElementRole.TEXT, "微信", box(400, 40, 600, 80)), el("e2", ElementRole.TEXT, "张三")),
            )
    }
}
