package dev.phoneagent.privileged;

// The answer of IPrivilegedCore.taskOnTop (protocol 11): what one read of the task list shows on
// one of the app's agent displays. state is a TopTaskState (CapabilityContract.kt); taskId,
// packages and others are set only when it is ON_TOP. A default instance is UNKNOWN.
parcelable TaskOnTop {
    int state;

    // The task on top of the display.
    int taskId = -1;

    // That task's packages: its base activity's and its top activity's. A page of a third package
    // between them is not among them.
    String[] packages;

    // The packages of the display's other tasks in the same read.
    String[] others;
}
