package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The main display of a [SimPhone]: home, its [apps] of one page each, and a browser that shows the
 * harness's fake pages as their HTML has them. A press of a page's button posts its form as `eval.js`
 * does, and the page is read again. Refs count the elements of a page in order, so an element that
 * takes another's place takes its ref.
 *
 * @param analyzer the product's: it says a screen's quality and fingerprint.
 * @param apps each app's rows now, by its package.
 */
internal class SimScreen(
    private val analyzer: SnapshotAnalyzer,
    private val apps: Map<String, () -> List<SimRow>>,
) : ScreenPort {
    private val http = HttpClient.newHttpClient()

    @Volatile private var page: Page = HOME_PAGE
    private val typed = mutableMapOf<String, String>()
    private var focused: String? = null
    private var reads = 0

    override val surface: SurfaceRef = SurfaceRef(0, SurfaceKind.MAIN)

    /** The latest screen read. */
    var latest: ScreenSnapshot = read()
        private set

    /** Asks its server for the open web page again, as `eval.js` does when the twins page changed. */
    fun reload() {
        try {
            page.url?.let(::web)
        } catch (ignoredClosed: IOException) {
            // The page outlived its server, as an open page may.
        }
    }

    /** Back to the launcher. */
    fun home() {
        page = HOME_PAGE
    }

    /** The ref, on [latest], of element [n] (from 0) whose name or hint is [label]. */
    fun ref(
        label: String,
        n: Int = 0,
    ): String =
        latest.elements
            .filter { it.name == label || it.hint == label }
            .getOrElse(n) { error("no element $n '$label' on ${latest.elements.map { e -> e.name ?: e.hint }}") }
            .ref.value

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot = read().copy(detail = options.detail)

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome {
        if (!check.proceed(read(), TouchMatch.EXACT)) {
            return ActionOutcome(
                ActionOutcome.Status.StaleRef(ActionOutcome.StaleReason.REJUDGED),
                ActionOutcome.Effect.UNKNOWN,
                latest,
            )
        }
        val tapped = (action as? UiAction.Tap)?.target
        if (tapped != null) {
            press(part(tapped))
        } else {
            val typing = checkNotNull(action as? UiAction.Type) { "the simulated screen takes no $action" }
            focused = part(checkNotNull(typing.target)).id.also { typed[it] = typing.text }
        }
        return done()
    }

    override suspend fun launch(target: LaunchTarget): ActionOutcome {
        typed.clear()
        focused = null
        page =
            when (target) {
                is LaunchTarget.App -> app(target.packageName)
                is LaunchTarget.Link -> web(target.uri)
                is LaunchTarget.SystemIntent -> error("the simulated phone sends no intent")
            }
        return done()
    }

    override suspend fun frame(
        maxEdge: Int,
        som: Boolean,
    ): Frame? = null

    override suspend fun awaitChange(timeoutMs: Long): Boolean = false

    private fun done(): ActionOutcome = ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.CHANGED, read())

    private fun part(target: Target): Part {
        val ref = (target as Target.Ref).ref
        return page.parts[latest.elements.indexOfFirst { it.ref == ref }]
    }

    private fun press(part: Part) {
        part.press()
        val post = part.post ?: return
        val body =
            (
                post.fields +
                    post.inputs.associate { id ->
                        page.parts.first { it.id == id }.field to typed[id].orEmpty()
                    }
            ).entries
                .joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val request =
            HttpRequest
                .newBuilder(URI(checkNotNull(page.url)).resolve(post.path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        check(status == NO_CONTENT) { "${post.path} answered $status" }
    }

    /** Reads the display, a web page as its server has it now. */
    private fun read(): ScreenSnapshot {
        page = page.url?.let(::web) ?: if (page.pkg in apps) app(page.pkg) else page
        val elements =
            page.parts.mapIndexed { i, part ->
                UiElement(
                    ref = ElementRef("e${i + 1}"),
                    role = part.role,
                    name = part.name.takeIf { part.role != ElementRole.INPUT },
                    value = typed[part.id]?.takeIf { part.role == ElementRole.INPUT },
                    hint = part.name.takeIf { part.role == ElementRole.INPUT },
                    bounds = Bounds(0, i * ROW, WIDTH, i * ROW + ROW - 1),
                    states = STATES[part.role].orEmpty() + focusOf(part),
                    window = 1,
                )
            }
        reads++
        latest =
            ScreenSnapshot(
                id = SnapshotId("s$reads"),
                surface = surface,
                pkg = page.pkg,
                activity = ACTIVITY,
                elements = elements,
                ocr = null,
                quality = analyzer.quality(elements, surface, emptySet()),
                flags = emptySet(),
                fingerprint = analyzer.fingerprint(page.pkg, ACTIVITY, elements, null),
            )
        return latest
    }

    private fun focusOf(part: Part): Set<ElementState> =
        if (part.role == ElementRole.INPUT && part.id == focused) setOf(ElementState.FOCUSED) else emptySet()

    private fun web(url: String): Page {
        val request = HttpRequest.newBuilder(URI(url)).build()
        val html = http.send(request, HttpResponse.BodyHandlers.ofString()).body()
        val parts =
            PART.findAll(html.substringAfter("<body>")).map { match ->
                val (tag, attributes, text) = match.destructured
                val values =
                    ATTRIBUTE
                        .findAll(
                            attributes,
                        ).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
                val id = values["id"].orEmpty()
                when (tag) {
                    "button" -> {
                        Part(ElementRole.BUTTON, unescape(text), id, post = postOf(values))
                    }

                    "input", "textarea" -> {
                        Part(
                            ElementRole.INPUT,
                            values["aria-label"] ?: id,
                            id,
                            values["name"].orEmpty(),
                        )
                    }

                    else -> {
                        Part(ElementRole.TEXT, unescape(text), id)
                    }
                }
            }
        return Page(BROWSER, url, parts.toList())
    }

    private fun postOf(values: Map<String, String>): Post {
        val fields = values["data-fields"]?.let { Json.parseToJsonElement(it).jsonObject }.orEmpty()
        return Post(
            values.getValue("data-post"),
            fields.mapValues { it.value.jsonPrimitive.content },
            values["data-inputs"].orEmpty().split(' ').filter(String::isNotEmpty),
        )
    }

    private fun app(pkg: String): Page =
        Page(pkg, null, apps.getValue(pkg)().map { Part(it.role, it.name, press = it.press) })

    private class Page(
        val pkg: String,
        val url: String?,
        val parts: List<Part>,
    )

    /** One element of a page; [id] and [field] are an input's, [post] a button's. */
    private class Part(
        val role: ElementRole,
        val name: String,
        val id: String = "",
        val field: String = "",
        val post: Post? = null,
        val press: () -> Unit = {},
    )

    private class Post(
        val path: String,
        val fields: Map<String, String>,
        val inputs: List<String>,
    )

    private companion object {
        const val BROWSER = "com.android.chrome"
        const val ACTIVITY = ".Main"
        const val ROW = 20
        const val WIDTH = 500
        const val NO_CONTENT = 204
        val HOME_PAGE = Page("com.google.android.apps.nexuslauncher", null, listOf(Part(ElementRole.TEXT, "Home")))
        val STATES =
            mapOf(
                ElementRole.BUTTON to setOf(ElementState.CLICKABLE),
                ElementRole.OTHER to setOf(ElementState.CLICKABLE),
                ElementRole.RADIO to setOf(ElementState.CLICKABLE),
                ElementRole.INPUT to setOf(ElementState.CLICKABLE, ElementState.EDITABLE),
            )
        val PART = Regex("<(h1|h2|p|span|label|button|input|textarea)\\b([^>]*)>([^<]*)")
        val ATTRIBUTE = Regex("([a-z-]+)=\"([^\"]*)\"")

        fun unescape(text: String) =
            text
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&")
    }
}

/** A row of an app's page on [SimScreen]: a [role] named [name]; a press of it does [press]. */
internal class SimRow(
    val role: ElementRole,
    val name: String,
    val press: () -> Unit = {},
)
