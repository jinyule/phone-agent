package dev.phoneagent.eval.device

import dev.phoneagent.core.adb.AdbSession

// Rejected: core's adb client is isolated; eval has its own typed commands.
internal fun pair(session: AdbSession) = session.toString()
