package dev.phoneagent.core.ports

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Result of `ScreenPort.act` / `launch` (phase1 §3.3). Expected failures are values here, not
 * exceptions; only an unusable surface throws [ScreenUnavailableException].
 *
 * @property status whether the action was performed.
 * @property effect what visibly happened afterwards.
 * @property after the snapshot read back after the screen settled, its `detail` the one the port
 *   read it at; `null` when it could not be read.
 * @property diff [after] compared with the snapshot the action was planned on, which [ScreenDiff.base]
 *   names; `null` when either is missing.
 * @property notes what else is known about how it was done, whatever the [status]. Left out of the
 *   encoding when empty, so logs written before it existed read and write the same.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class ActionOutcome(
    val status: Status,
    val effect: Effect,
    val after: ScreenSnapshot? = null,
    val diff: ScreenDiff? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val notes: Set<OutcomeNote> = emptySet(),
) {
    /** Whether the action was carried out. */
    @Serializable
    public sealed interface Status {
        /** Performed. */
        @Serializable
        @SerialName("ok")
        public data object Ok : Status

        /**
         * Not done as requested: it may have partly happened, or whether it happened cannot be
         * told; [reason] says what is known, for the model, in English. It may quote the screen, so
         * the runtime passes it on only when this outcome's [after] was judged shown, and a fixed
         * text otherwise (policy-rules §6.4). A launch refused for a known kind of reason is
         * [LaunchRefused], which tells the model that kind whatever was shown.
         */
        @Serializable
        @SerialName("failed")
        public data class Failed(
            /** Why, e.g. "element not clickable". */
            val reason: String,
        ) : Status

        /**
         * Not attempted because a device-side guard refused it. [reason] reaches the model on the
         * same terms as [Failed.reason]. A refusal because the action would land on this app's own
         * UI is [OwnApp], not this.
         */
        @Serializable
        @SerialName("refused")
        public data class Refused(
            /** Which guard and why. */
            val reason: String,
        ) : Status

        /**
         * Not attempted: it would land on this app's own UI (a touch on it, a key while it is in
         * front, a launch that opens it). It carries no reason, so the model is told a fixed text
         * that quotes nothing of the screen, whatever was judged shown.
         */
        @Serializable
        @SerialName("own_app")
        public data object OwnApp : Status

        /**
         * The target ref no longer matches an element, or not reliably; or, for a tap at a point,
         * something else at the point would take it now; or a touch would land on the soft
         * keyboard; or the action, judged again on the display read for it, may not be made there:
         * nothing was done on the device, and the model must use a fresh screen.
         * [reason] says why.
         */
        @Serializable
        @SerialName("stale_ref")
        public data class StaleRef(
            /** Why the planned element was not found again. */
            val reason: StaleReason,
        ) : Status

        /**
         * A launch (`ScreenPort.launch` only) that a guard on the device would not make, for a
         * known kind of [reason]: nothing was opened. It carries no free text, only the kind, so
         * the model is told it in fixed words that quote nothing of the screen, whatever was
         * judged shown. A launch refused for any other reason is [Failed] or [Refused]. A port
         * that returns it for an action broke `ScreenPort.act`: the runtime records it as returned
         * and tells the model a [Failed] whose reason is withheld.
         */
        @Serializable
        @SerialName("launch_refused")
        public data class LaunchRefused(
            /** What kind of refusal it was. */
            val reason: LaunchRefusal,
        ) : Status
    }

    /**
     * Why a launch was refused ([Status.LaunchRefused]). [hint] is what the model is told, in
     * English, with the launch's target as "it": the kind only, never which page, permission or
     * app op it was (another app's details). Tool results add what to do next, which depends on
     * whether an app or a link was opened.
     */
    @Serializable
    public enum class LaunchRefusal(
        /** The model-facing explanation (tools show it with the refusal). */
        public val hint: String,
    ) {
        /** The user has the app open on the main display, or is opening it. */
        IN_USE_ON_MAIN("the user has this app open on their screen right now; it cannot be opened in the background"),

        /** Another agent display has the app. */
        IN_USE_BY_AGENT("another task is using this app"),

        /** The page always reuses its app's task, which is, or may be, outside this display. */
        TASK_ELSEWHERE(
            "the page it opens reuses its app's one task, which may be open outside the background display " +
                "(on the user's screen or in their recent apps), so it was not opened here",
        ),

        /**
         * The phone is locked, or whether it is cannot be read: the hint says both, as the device
         * does not tell them apart.
         */
        LOCKED("the phone is locked, or PhoneAgent cannot confirm that it is unlocked; nothing is opened then"),

        /** The page belongs to another app and is not exported. */
        NOT_EXPORTED("the page it opens is internal to its app, which does not let other apps open it"),

        /** The page asks for a permission this app does not hold. */
        PERMISSION_NOT_HELD(
            "its app lets only apps holding a certain permission open the page it opens, " +
                "and PhoneAgent does not hold it",
        ),

        /**
         * The app op of a permission the page needs is not allowed for this app, or could not be
         * read: the hint says both, as the device does not tell them apart.
         */
        APP_OP_UNCONFIRMED(
            "PhoneAgent cannot confirm that it may use a permission needed to open it: " +
                "the phone does not allow it, or does not tell",
        ),

        /** The intent's action needs a runtime permission this app asks for and was not granted. */
        ACTION_PERMISSION_NOT_HELD("it needs a permission that PhoneAgent asks for and the user has not granted"),

        /**
         * The request itself was refused: data that cannot be passed, several pages that could
         * take it, or an app name that is not taken.
         */
        REQUEST_REFUSED(
            "the request to open it was refused (data that cannot be passed, several pages of the app that could " +
                "open it, or an app name that is not taken)",
        ),

        /** A link or intent that several apps handle, none of them the default. */
        NO_DEFAULT_APP("several apps can open it and none is the default"),
    }

    /**
     * Why a ref planned on an earlier snapshot was not found again ([Status.StaleRef]). [hint] is
     * what the model is told, in English, with the target as "it"; it quotes nothing of the screen.
     * KEYBOARD, COVERED and REJUDGED are told otherwise: tool results tell of them in words of their
     * own, at a point or at an element, so their hints only describe them (logs, tests) and never
     * reach the model.
     */
    @Serializable
    public enum class StaleReason(
        /** The model-facing explanation (tools show it with the stale result). */
        public val hint: String,
    ) {
        /** The snapshot the action was planned on, or the one the policy judged it on, is no longer remembered. */
        FORGOTTEN("the screen it was planned or allowed on is too old to check against"),

        /** What tells it apart outside lists changed (a label of its window), or its window is gone. */
        WINDOW_CHANGED("the screen around it changed since it was planned"),

        /** A label of its row changed, or the row is gone. */
        ROW_CHANGED("its row changed since it was planned; read the screen again and use its new ref"),

        /** It, or the element now alike, was read only in part or sits in a row cut down to its controls. */
        UNRELIABLE(
            "it cannot be told apart reliably, because the screen was read only in part or its row is cut off; " +
                "if its row is cut off, scroll it into view, then read the screen again; " +
                "a touch at its position will not reach it either",
        ),

        /**
         * It is there, but not where it was when planned, or where the screen the policy judged the
         * action on gives it, when that is another; or that screen gives its ref to another element
         * of the screen now; or a press on it would now go elsewhere than the planned snapshot, or
         * that screen, gives it: to another element, to one where that gave none, or to none where
         * that gave one. Also a touch at a point the planned snapshot gives (a tap at coordinates,
         * a swipe, a tap by ref made as a touch) when the display is no longer the size that
         * snapshot was read at.
         */
        MOVED("it moved or changed since it was planned or allowed"),

        /** Several elements are alike and none can be told for it. */
        AMBIGUOUS("several elements now match it"),

        /** Nothing on the screen now is it, or the screen the policy judged the action on did not show it. */
        NOT_FOUND("it is not on the screen now, or was not on the one it was allowed on"),

        /**
         * The touch, at a point or at its center, would land on the soft keyboard, whatever the
         * screen it was planned on showed there: the policy judges what lies under the keyboard,
         * never its keys.
         */
        KEYBOARD("the soft keyboard covers it, so a touch would press a key"),

        /**
         * The touch, at a point or at its center, may land on a window the policy never saw into
         * there, whatever the screen it was planned on showed: one the screen read leaves out or
         * cannot read (another app's accessibility overlay, a status or navigation bar, the
         * split-screen divider), one the read ran out of nodes to visit in or before, or, the
         * touch otherwise reaching what each screen showed at its point, one the read got only in
         * part, whatever takes the touch there (a node it missed may take a touch anywhere in its
         * window), or one holding nothing the policy judged at that point.
         */
        COVERED(
            "it cannot be confirmed that a touch there would land on window content that was checked",
        ),

        /**
         * The display as the port read it for the action, just before making it, was judged again
         * (`ScreenPort.act`'s `check`) and the action may not be made on it: what it would do there
         * now is not what was allowed or approved. Tool results tell of it in words of their own,
         * so this hint only describes it.
         */
        REJUDGED("what it would do on the screen now is not what was allowed or approved"),
    }

    /** Observed effect of the action. */
    @Serializable
    public enum class Effect {
        /** The screen changed. */
        CHANGED,

        /** Nothing visible changed. */
        NO_CHANGE,

        /** A different app came to the front of the surface. */
        NEW_APP,

        /** The app jumped to the main display and was moved back. */
        SPILLED_BACK,

        /**
         * The action opened a page in the app the user is using on the main display; it was left
         * there, not moved, so as not to disturb the user. Only on an agent display.
         */
        OPENED_FOR_USER,

        /** The app showed a rate-limit or "too fast" notice. */
        RATE_LIMITED,

        /** The new page is FLAG_SECURE. */
        SECURE_PAGE,

        /** Not determined (e.g. the action failed or the screen could not be read back). */
        UNKNOWN,
    }
}

/** Something an [ActionOutcome] says about how it was done, besides its status and effect. */
@Serializable
public enum class OutcomeNote {
    /**
     * A cold launch ([LaunchTarget.App.cold]) on the agent display whose process restart the helper
     * did not confirm: it kept the process because the app has, or may have, tasks elsewhere, or the
     * restart failed or could not be confirmed (a force-stop that timed out may still have stopped
     * it). The helper does not tell these apart. What the app kept in memory may still be there.
     */
    NOT_RESTARTED,

    /**
     * A tap or ENTER whose first read back showed no change, after which a window came up or changed
     * on the display, but the display was not read again in time (it did not settle, or the read
     * was given up at the action's deadline). The outcome's screen is that first read back: it may
     * be out of date, and the effect it gives (no change) may not be the action's. An outcome whose
     * screen was read again after that (the app moved back from the main display) does not carry it.
     */
    LATE_READ_UNFINISHED,
}

/**
 * A captured frame. Not a data class: [bytes] is compared by identity.
 *
 * @property bytes encoded image ([mime]).
 * @property mime e.g. `image/jpeg`.
 * @property width pixel width after scaling, > 0.
 * @property height pixel height after scaling, > 0.
 * @property som whether Set-of-Mark boxes with element numbers are drawn on it.
 */
public class Frame(
    public val bytes: ByteArray,
    public val mime: String,
    public val width: Int,
    public val height: Int,
    public val som: Boolean,
) {
    init {
        require(width > 0 && height > 0) { "Frame size must be positive, got ${width}x$height" }
        require(mime.startsWith("image/")) { "Frame mime must be image/*, got '$mime'" }
    }
}

/**
 * The surface behind a [ScreenPort] cannot be used at all (display released, accessibility
 * service disconnected, helper gone). Per-action failures are [ActionOutcome.Status] instead.
 */
public class ScreenUnavailableException(
    message: String,
    cause: Throwable? = null,
) : java.io.IOException(message, cause)
