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
    // read. When false, packages or others lack the packages of a task whose activity the system
    // did not report, so together they are not every package the display's tasks use.
    boolean complete;
}
