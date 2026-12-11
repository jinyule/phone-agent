package dev.phoneagent.privileged;

// The answer of IPrivilegedCore.taskOnTop (protocol 11): what one read of the task list shows on
// one of the app's agent displays. state is a TopTaskState (CapabilityContract.kt); taskId,
// packages, others and complete are set only when it is ON_TOP. A default instance is UNKNOWN.
parcelable TaskOnTop {
    int state;

    // The task on top of the display.
    int taskId = -1;

    // That task's packages: its base activity's and its top activity's. A page of a third package
    // between them is not among them.
    String[] packages;

    // The packages of the display's other tasks in the same read.
    String[] others;

    // Since protocol 12: whether the base and the top activity of every task on the display were
    // read. When false, the package of an activity the system did not report may be missing from
    // packages and others, so together they may not be every package the display's tasks use; the
    // packages that were read are there all the same. Since protocol 13 it is false too when the
    // read was cut at the list's limit, which may leave out tasks of the display under the top one.
    boolean complete;
}
