package dev.phoneagent.core.ports

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What an action is aimed at: an element of the snapshot it was planned on, or a point. */
@Serializable
public sealed interface Target {
    /** An element by its ref in the snapshot named by `ScreenPort.act(on = …)`. */
    @Serializable
    @SerialName("ref")
    public data class Ref(
        /** The element handle. */
        val ref: ElementRef,
    ) : Target

    /** A point in normalized coordinates (0–999 on both axes). */
    @Serializable
    @SerialName("point")
    public data class Point(
        /** Horizontal coordinate, 0–999. */
        val x: Int,
        /** Vertical coordinate, 0–999. */
        val y: Int,
    ) : Target {
        init {
            require(ScreenCoordinates.isValid(x) && ScreenCoordinates.isValid(y)) {
                "Point ($x,$y) outside 0..${ScreenCoordinates.MAX}"
            }
        }
    }
}

/** A UI gesture or input on one surface (phase1 §3.3). Validated tool arguments become one of these. */
@Serializable
public sealed interface UiAction {
    /** Tap, or long-press when [long]. */
    @Serializable
    @SerialName("tap")
    public data class Tap(
        /** What to tap. */
        val target: Target,
        /** Long-press instead of tap. */
        val long: Boolean = false,
    ) : UiAction

    /** Enter [text]; replaces the field's content unless [append]; presses IME action when [submit]. */
    @Serializable
    @SerialName("type")
    public data class Type(
        /** Field to type into, or `null` for the focused field. */
        val target: Target?,
        /** Text to enter. */
        val text: String,
        /** Keep existing content and add [text] at the end. */
        val append: Boolean = false,
        /** Submit after typing (IME action / enter). */
        val submit: Boolean = false,
    ) : UiAction

    /** Scroll one page in [direction] (content moves so that what lies in [direction] comes into view). */
    @Serializable
    @SerialName("scroll")
    public data class Scroll(
        /** Scrollable container, or `null` for the main one. */
        val target: Target?,
        /** Where to reveal content. */
        val direction: Direction,
    ) : UiAction

    /** Raw swipe between two points. */
    @Serializable
    @SerialName("swipe")
    public data class Swipe(
        /** Start point. */
        val from: Target.Point,
        /** End point. */
        val to: Target.Point,
        /** Gesture duration, > 0. */
        val durationMs: Long,
    ) : UiAction {
        init {
            require(durationMs > 0) { "Swipe duration must be > 0, got $durationMs" }
        }
    }

    /** Press a whitelisted system key. */
    @Serializable
    @SerialName("key")
    public data class Key(
        /** The key. */
        val key: SystemKey,
    ) : UiAction

    /** Turn a wheel picker until it shows [value]. */
    @Serializable
    @SerialName("set_wheel")
    public data class SetWheel(
        /** The picker. */
        val target: Target,
        /** Desired visible value. */
        val value: String,
    ) : UiAction
}

/** Scroll direction. */
@Serializable
public enum class Direction {
    /** Reveal content above. */
    UP,

    /** Reveal content below. */
    DOWN,

    /** Reveal content to the left. */
    LEFT,

    /** Reveal content to the right. */
    RIGHT,
}

/** The only system keys the agent may press (phase1 §5 `phone_key`). */
@Serializable
public enum class SystemKey {
    /** Back. */
    BACK,

    /** Home of the surface. */
    HOME,

    /** Enter / IME action. */
    ENTER,
}

/** What `ScreenPort.launch` opens. No variant accepts an arbitrary Intent (phase1 §5 `phone_intent`). */
@Serializable
public sealed interface LaunchTarget {
    /**
     * An installed app by package name. [cold] asks to open it fresh, at its launcher activity in a
     * cleared task (`FLAG_ACTIVITY_CLEAR_TASK`); it is a request, not a promise. On the main display
     * the process is not restarted (in-memory state may survive). On the agent display the
     * privileged helper tries to restart it too, but may downgrade the launch and leave the app's
     * earlier state; when it does not confirm the restart the outcome carries
     * [OutcomeNote.NOT_RESTARTED], which names no reason.
     */
    @Serializable
    @SerialName("app")
    public data class App(
        /** Android package name. */
        val packageName: String,
        /** Ask to start it afresh at its launcher activity; see the class comment for what may be kept. */
        val cold: Boolean = false,
    ) : LaunchTarget {
        init {
            require(isPackageName(packageName)) { "Invalid package name '$packageName'" }
        }
    }

    /**
     * A link to open. Adapters open it only as a browsable `ACTION_VIEW` of the parsed URI, never
     * by parsing it into an Intent (`Intent.parseUri`), so a link cannot name a component, extras
     * or flags; and only when its scheme (case-insensitive) is in [SCHEMES]. Any other link fails
     * without touching the device; tools refuse it before that.
     */
    @Serializable
    @SerialName("link")
    public data class Link(
        /** Absolute URI. */
        val uri: String,
    ) : LaunchTarget {
        init {
            require(uri.contains(':') && uri.isNotBlank()) { "Link must be an absolute URI, got '$uri'" }
        }

        /** The scheme whitelist shared by tools and adapters. */
        public companion object {
            /**
             * The only schemes a link may have, in lower case: web pages (`https`, `http`), a place in
             * the maps app (`geo`), the mail composer (`mailto`), an app's store page (`market`).
             * App-specific deep links are not here: each needs its own review before it is added.
             */
            public val SCHEMES: Set<String> = setOf("https", "http", "geo", "mailto", "market")
        }
    }

    /**
     * A whitelisted system intent. [fields] are the kind-specific arguments; their keys and
     * required/optional status per [kind] are fixed in phase1 §5 (`phone_intent` field keys).
     * A missing required key yields `ActionOutcome.Status.Failed` naming the expected keys.
     */
    @Serializable
    @SerialName("system")
    public data class SystemIntent(
        /** Which intent. */
        val kind: SystemIntentKind,
        /** Kind-specific arguments (e.g. `time`, `text`, `number`). */
        val fields: Map<String, String> = emptyMap(),
    ) : LaunchTarget
}

/** Intents `phone_intent` may fire. */
@Serializable
public enum class SystemIntentKind {
    /** Set an alarm. */
    ALARM,

    /** Start a timer. */
    TIMER,

    /** Insert a calendar event. */
    CALENDAR,

    /** Share text through the system share sheet. */
    SHARE,

    /** Open the dialer with a number (never places the call). */
    DIAL,

    /** Start navigation to a place. */
    NAVIGATE,

    /** Open a whitelisted settings page. */
    SETTINGS,
}

/**
 * Whether [text] is a Java package name: two or more segments joined by `.`, each an ASCII letter
 * and then ASCII letters, digits and `_`; what `[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+`
 * matches. Checked without a regex, in time in proportion to [text] and constant stack, however
 * many segments it has.
 */
internal fun isPackageName(text: String): Boolean {
    val segments = text.split('.')
    return segments.size >= 2 && segments.all(::isSegment)
}

private fun isSegment(segment: String): Boolean =
    segment.isNotEmpty() &&
        segment[0].isAsciiLetter() &&
        segment.all { it.isAsciiLetter() || it in '0'..'9' || it == '_' }

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
