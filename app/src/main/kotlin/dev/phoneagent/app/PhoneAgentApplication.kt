package dev.phoneagent.app

import android.app.Application
import dev.phoneagent.app.adb.HelperAutoLaunch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor

/** Process start: once the built-in adb client is paired, the app keeps its helper running (phase1 §2.2). */
class PhoneAgentApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        startUp()
    }

    /**
     * Hands [start] (automatic helper launches) to [background] and returns: it reads the pairing
     * record and may create the client's directory, disk I/O that must not hold up the main thread
     * while the first activity starts (m2-notes 14:2x, WP13 B r1 S9-e).
     */
    internal fun startUp(
        background: Executor = Dispatchers.IO.asExecutor(),
        start: () -> Unit = { HelperAutoLaunch.startIfPaired(this) },
    ) {
        background.execute(start)
    }
}
