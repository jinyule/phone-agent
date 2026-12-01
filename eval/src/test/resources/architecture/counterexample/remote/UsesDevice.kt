package dev.phoneagent.eval.remote

import dev.phoneagent.eval.device.Adb

// Rejected: the model's tools reaching adb.
internal fun adbTool(adb: Adb) = adb.hashCode()
