package dev.phoneagent.privileged

/**
 * Result of `IPrivilegedCore.startActivity` (docs/design/phase1-architecture.md §3.5).
 *
 * Anything other than [OK] and [COLD_IGNORED] means nothing was started. The helper never starts
 * an app the user is currently using on the main screen: that would pull the user's screen away.
 */
public object StartResult {
    /** Started on the requested display. */
    public const val OK: Int = 0

    /**
     * The user has this app visible on the main screen; nothing was started. From protocol 21 a task
     * the system has asked to show counts too (`TaskInfo.isVisibleRequested`): one the user is
     * opening, whose window is not drawn yet; before, only a task shown (`TaskInfo.isVisible`) did.
     */
    public const val IN_USE_ON_MAIN: Int = 1

    /** Nothing can handle the intent (no launcher entry, no matching activity, no such component). */
    public const val NOT_FOUND: Int = 2

    /**
     * The helper could not inspect or start it; the reason is in logcat. This includes an intent
     * the `am start` fallback cannot carry: extras (protocol 4) or ClipData (protocol 6).
     */
    public const val ERROR: Int = 3

    /**
     * Started, but the requested cold start was downgraded: nothing was force-stopped, because the
     * app has tasks elsewhere, or (protocol 14) the task list was read at its limit, so it may have
     * tasks the system left out; or the force-stop was tried and did not succeed (`am force-stop`
     * failed, could not run or timed out), so the app may or may not have been stopped. Either way
     * the app was then started as asked. In protocol 14 the intent of the second case went without
     * `FLAG_ACTIVITY_CLEAR_TASK`; from protocol 15 it goes as the app sent it, as in the first
     * case: a start no longer reuses a task on another display (see [TASK_ELSEWHERE]), so the flag
     * can only clear a task of the app on this agent display. It is a request: a start that lands
     * in a new task clears nothing.
     */
    public const val COLD_IGNORED: Int = 4

    /** Another agent display already runs this app (a parallel task owns it). */
    public const val IN_USE_BY_AGENT: Int = 5

    /**
     * Refused by the helper: not its own display, another user, a malformed intent, or (protocol
     * 2) an intent that may carry another intent (from protocol 4: any extra of a type not on the
     * helper's list), has several handlers, or names an activity the app itself could not start
     * (not exported, or guarded by a permission the app lacks). From protocol 6 the last is the
     * activity manager's whole check for the app's uid: the application's permission when the
     * activity declares none, the app op of that permission, and the runtime permission an action
     * such as ACTION_CALL is tied to. From protocol 21 an activity the app could not start itself
     * has a code of its own for each reason ([NOT_EXPORTED], [PERMISSION_NOT_HELD], [APP_OP_DENIED],
     * [ACTION_PERMISSION_NOT_HELD]); this code keeps the rest.
     */
    public const val REFUSED: Int = 6

    /**
     * The phone is locked, or the helper could not tell whether it is: nothing is started while
     * the user is away (protocol 2). From protocol 4, `probe()` reports the second case under
     * [ProbeKeys.Step.LOCK].
     */
    public const val LOCKED: Int = 7

    /**
     * Not started (protocol 15): the activity is one the helper counts as always reusing its task,
     * and the app has a task on another display, or may have (a task list read at its limit). The
     * system would move that task, the user's, onto the agent display. `launchMode` singleTask and
     * singleInstance always reuse a task, and the pages above the activity in it are cleared;
     * `documentLaunchMode` never reuses one too, as the system drops `FLAG_ACTIVITY_MULTIPLE_TASK`
     * for it, except with `launchMode` singleInstancePerTask, which keeps that flag. The helper
     * counts every never activity all the same and refuses rather than starts it. Nothing was done,
     * not even a force-stop. Other activities get a new task instead (`FLAG_ACTIVITY_MULTIPLE_TASK`)
     * when the app's task may be elsewhere. A task on another agent display is [IN_USE_BY_AGENT] only
     * when the read shows the app at its base or top. One known as the app's only by the activity it
     * was started with (other apps' pages at both ends), and one left out of a read at its limit,
     * are not: for them the answer is this code, and other activities get a new task.
     */
    public const val TASK_ELSEWHERE: Int = 8

    /**
     * Not started (protocol 21; before, [REFUSED]): the intent resolves to another app's activity
     * that is not exported, so the app could not start it itself.
     */
    public const val NOT_EXPORTED: Int = 9

    /**
     * Not started (protocol 21; before, [REFUSED]): the activity is another app's and requires a
     * permission the app's uid does not hold (the activity's own, or its application's when it
     * declares none).
     */
    public const val PERMISSION_NOT_HELD: Int = 10

    /**
     * Not started (protocol 21; before, [REFUSED]): the app op of a permission the start needs (the
     * activity's, or the one its action is tied to) is not allowed for the app, or the helper could
     * not read it.
     */
    public const val APP_OP_DENIED: Int = 11

    /**
     * Not started (protocol 21; before, [REFUSED]): the action is tied to a runtime permission (such
     * as ACTION_CALL to CALL_PHONE) that the app requests but has not been granted.
     */
    public const val ACTION_PERMISSION_NOT_HELD: Int = 12
}

/**
 * Negative results of `IPrivilegedCore.createDisplay`; zero or above is the new display id.
 * The reason is always in logcat, and `probe()` reports whether displays work at all.
 */
public object DisplayResult {
    /** The surface, size or density was not acceptable, or (protocol 3) the API level is below 34. */
    public const val REFUSED: Int = -2

    /**
     * The platform refused to create the display, or (protocol 3) its keyboard would have opened
     * on the user's screen, or (protocol 4) its IME policy could not be read back. Such a display
     * is released again; if that release fails it waits for `releaseAll` and no capability
     * accepts it.
     */
    public const val FAILED: Int = -1
}

/** Result of `IPrivilegedCore.grantSelf`. */
public object GrantResult {
    /** The app holds the permission now. */
    public const val GRANTED: Int = 0

    /** Not one of the permissions the helper may grant. */
    public const val NOT_ALLOWED: Int = 1

    /** The grant failed or could not be confirmed; the reason is in logcat. */
    public const val FAILED: Int = 2
}

/**
 * Result of `IPrivilegedCore.setAudioMuted` (protocol 17; before, a boolean that was true only for
 * [DONE]): what the mute or unmute did to the package's `PLAY_AUDIO` app-op, as the helper read it
 * back after the command, whatever the command's exit status said.
 */
public object MuteResult {
    /** The mode read back is the one written; for an unmute, also when this helper had nothing to restore. */
    public const val DONE: Int = 0

    /**
     * Nothing changed and the helper knows why: not an installed package, the mode before could not
     * be recorded, a mute once the helper has begun to shut down, or a command that failed with the
     * mode read back as before.
     */
    public const val NOT_DONE: Int = 1

    /**
     * The command reported success, but the mode read back is still the one before: the system
     * dropped the write (a vivo phone does so for the shell user's `PLAY_AUDIO` writes).
     */
    public const val IGNORED: Int = 2

    /** The mode could not be read back, or it is neither the one written nor the one before. */
    public const val UNCERTAIN: Int = 3
}

/**
 * `TaskOnTop.state`, the answer of `IPrivilegedCore.taskOnTop` (protocol 11). The hand-out reads
 * the task it moves and the packages that go with it from one answer, so that both come from the
 * same read of the task list.
 */
public object TopTaskState {
    /**
     * Not known: the display is not one of the app's agent displays (the main display neither),
     * the task list could not be read, or the read was cut at its limit with none of the display's
     * tasks in it (protocol 13). The default of a `TaskOnTop`.
     */
    public const val UNKNOWN: Int = 0

    /**
     * `taskId` is on top: `packages` are its base activity's and its top activity's packages (a
     * page of a third package between them is not among them), `others` those of the display's
     * other tasks, all from the same read. `complete` is false when the base or the top activity
     * of a task on the display was not reported (protocol 12): the package of an activity the
     * system did not report may then be missing from both, and the packages that were read are
     * given all the same. It is false too when the read was cut at its limit (protocol 13): tasks
     * of the display after the limit may be missing, though not the one on top, as the system
     * lists visible tasks first (unless 100 or more are visible). That holds as long as the
     * display's first task listed is its top one and is requested visible, which the system's
     * order does not promise for a top task that is hidden or in a transition.
     */
    public const val ON_TOP: Int = 1

    /** The display has no task. */
    public const val EMPTY: Int = 2
}

/**
 * Keys of the `Bundle` returned by `IPrivilegedCore.probe`: [STEPS] and [RESULTS] are parallel
 * arrays, one entry per capability that was exercised, in the order they ran. A result is
 * [RESULT_OK] or a one-line reason why that capability is unavailable on this device.
 */
public object ProbeKeys {
    /** Every step succeeded; from protocol 4 this includes reading the lock state ([Step.LOCK]). */
    public const val OK: String = "ok"

    /** Names of the steps that ran, in order. */
    public const val STEPS: String = "steps"

    /** [RESULT_OK] or the failure reason, one per step. */
    public const val RESULTS: String = "results"

    /** Value in [RESULTS] for a step that worked. */
    public const val RESULT_OK: String = "ok"

    /** Step names, in the order [STEPS] lists them. */
    public object Step {
        /** Creating the virtual display. */
        public const val DISPLAY: String = "display"

        /** Keeping the IME on the agent display. */
        public const val IME: String = "ime"

        /** Reading the task list. */
        public const val TASKS: String = "tasks"

        /** Injecting one harmless tap. */
        public const val INPUT: String = "input"

        /** Watching the main screen. */
        public const val MAIN_SCREEN: String = "mainScreen"

        /**
         * Reading whether the phone is locked (protocol 4). Locked or not is `ok`; only a lock
         * state that cannot be read fails, because `startActivity` then answers [StartResult.LOCKED].
         */
        public const val LOCK: String = "lock"

        /**
         * Releasing the virtual display again. From protocol 5 a release that fails is reported
         * here (the display then waits for `releaseAll`); before, this step was always `ok`.
         */
        public const val RELEASE: String = "release"
    }
}

/**
 * Keys of the `Bundle` returned by `IPrivilegedCore.mainArrivals`: parallel arrays, one entry per
 * task that surfaced on the main screen, oldest first (a `Bundle` has no list of objects).
 */
public object ArrivalKeys {
    /** `int[]` task ids. */
    public const val TASK: String = "task"

    /** `String[]` package of the task's top activity; an entry may be null. */
    public const val PACKAGE: String = "package"

    /**
     * `String[]` package of the task's base activity, the one it was started with: another app's
     * page (a permission dialog) may be on top of it. An entry may be null.
     */
    public const val BASE_PACKAGE: String = "basePackage"

    /** `String[]` class name of the task's top activity; an entry may be null. */
    public const val ACTIVITY: String = "activity"

    /** `int[]` user the task belongs to, -1 when unknown. */
    public const val USER: String = "user"

    /** `long[]` `SystemClock.uptimeMillis` when the task was first seen on top. */
    public const val AT: String = "at"

    /** `int[]` display the task was on before, [FROM_NEW] when it was not seen before. */
    public const val FROM: String = "from"

    /** `boolean[]` the same task stayed on top and only its top activity changed. */
    public const val SAME_TASK: String = "sameTask"

    /** `boolean[]` an ordinary app activity (not launcher, recents or assistant). */
    public const val STANDARD: String = "standard"

    /** `int[]` display the task is on right now, -1 when it is gone. */
    public const val NOW: String = "now"

    /**
     * `long[]` (protocol 10) the arrival's number: the helper numbers the arrivals it records from
     * 0 as it starts, one more for each, so they are strictly increasing in a reply and an arrival
     * answered again has the same one. Unique only within one helper process.
     */
    public const val SEQ: String = "seq"

    /** `boolean` the window was watched through the task-stack listener instead of polling. */
    public const val LISTENING: String = "listening"

    /** Value in [FROM] for a task that was not seen on any display before. */
    public const val FROM_NEW: Int = -1
}
