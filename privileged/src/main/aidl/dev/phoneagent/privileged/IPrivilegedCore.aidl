package dev.phoneagent.privileged;

import android.content.Intent;
import android.os.Bundle;
import android.view.Surface;
import dev.phoneagent.privileged.TaskOnTop;

// Typed surface of the shell-uid (2000) helper (docs/design/phase1-architecture.md §3.5).
// There is deliberately no "run a command" method.
//
// Wire rules:
// - Every method has an explicit transaction id. Ids 1-4 are frozen: the same id and signature
//   in every protocol version, so any app build can read a helper's version and identity and
//   make it release and exit, whatever version the helper runs (engineering-baseline §6).
// - The descriptor dev.phoneagent.privileged.IPrivilegedCore is frozen too: no annotation (such as
//   @Descriptor) on the interface, and the package stays.
// - Every method here (transactions FIRST..LAST_CALL_TRANSACTION) accepts only the app uid the
//   helper was started for; other callers get SecurityException. The framework's system
//   transactions skip this guard and expose no capability; DUMP and SHELL_COMMAND are guarded too.
// - A method the helper does not implement throws UnsupportedOperationException whose message
//   starts with PrivilegedError.NOT_IMPLEMENTED.
// - No call answers with a made-up zero: a failure Parcel cannot carry arrives as
//   IllegalStateException naming it (protocol 3).
// - Any change to this file must bump PrivilegedProtocol.VERSION and append the new fingerprint
//   to privileged/protocol-history.txt (checked by :privileged:verifyPrivilegedProtocol).
interface IPrivilegedCore {
    // ---- Frozen (ids 1-4). ----

    // PrivilegedProtocol.VERSION compiled into the helper.
    int protocolVersion() = 1;

    // [uid, pid] of the helper process; later versions may append elements, never reorder.
    int[] identity() = 2;

    // Releases everything the helper holds for the app (displays, mutes); idempotent.
    void releaseAll() = 3;

    // releaseAll(), then the helper process exits.
    oneway void shutdown() = 4;

    // ---- Capabilities. ----

    // Capability probe: builds a small display and injects one harmless tap.
    Bundle probe() = 10;

    // Flags grow with the API level; returns the displayId, negative on error.
    int createDisplay(in Surface s, int w, int h, int dpi) = 11;

    void releaseDisplay(int displayId) = 12;

    // Does not start an app the user is currently using on the main screen, nor anything while
    // the phone is locked; see StartResult.
    int startActivity(int displayId, in Intent intent, int userId, boolean cold) = 13;

    int topTask(int displayId) = 14;

    boolean moveTask(int taskId, int displayId) = 15;

    // Starts watching the main screen before an action.
    int watchMainScreen(int windowMs) = 16;

    // After the action: tasks that surfaced on the main screen since sinceUptimeMs.
    Bundle mainArrivals(long sinceUptimeMs) = 17;

    boolean injectStroke(int displayId, in int[] xs, in int[] ys, in long[] t) = 18;

    // Allow-listed key codes only.
    boolean injectKey(int displayId, int keyCode) = 19;

    // MuteResult (protocol 17): what the write did, as read back.
    int setAudioMuted(String pkg, boolean muted) = 20;

    // Only WRITE_SECURE_SETTINGS is allowed.
    int grantSelf(String permission) = 21;

    // The task on top of one of the app's agent displays and its packages, with those of the
    // display's other tasks, from one read of the task list; UNKNOWN for any other display, the
    // main one included, and when the list cannot be read (protocol 11). Whether every task's
    // packages were read is in complete (protocol 12). A read cut at the list's limit is not
    // complete, and UNKNOWN when none of the display's tasks is in it (protocol 13). A list that
    // changes while it is read fails the call (IllegalStateException).
    TaskOnTop taskOnTop(int displayId) = 22;
}
