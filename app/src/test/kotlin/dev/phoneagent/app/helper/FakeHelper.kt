package dev.phoneagent.app.helper

import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.view.Surface
import dev.phoneagent.privileged.IPrivilegedCore
import dev.phoneagent.privileged.PrivilegedError
import dev.phoneagent.privileged.PrivilegedProtocol
import dev.phoneagent.privileged.TaskOnTop
import dev.phoneagent.privileged.handoff.HandoffContract

/**
 * In-process stand-in for the helper's Binder. Records the calls the app makes and lets a test
 * kill it ([die]) the way a dead remote process would, let it go without a death notice yet
 * ([vanish]), as a frozen app process sees it, or fail its pings while it runs ([pingFails]).
 */
class FakeHelper(
    var reportedIdentity: IntArray = intArrayOf(HandoffContract.SHELL_UID, PID),
    var protocol: Int = PrivilegedProtocol.VERSION,
    var failIdentity: Exception? = null,
    var failLink: Boolean = false,
    /** Runs inside [identity], while the app is admitting this helper. */
    var onIdentity: () -> Unit = {},
    var failRelease: Exception? = null,
) : IPrivilegedCore.Stub() {
    /** What [protocolVersion] throws instead of answering; null answers [protocol]. */
    var failProtocol: Exception? = null

    /** What [probe] does; by default it refuses as the A-stage helper does. */
    var onProbe: () -> Bundle = { throw PrivilegedError.notImplemented("probe") }

    /** What [createDisplay] does; by default it refuses as the A-stage helper does. */
    var onCreateDisplay: () -> Int = { throw PrivilegedError.notImplemented("createDisplay") }
    val calls = mutableListOf<String>()
    private val recipients = mutableListOf<IBinder.DeathRecipient>()

    val linked: Int get() = recipients.size

    /** Runs inside [unlinkToDeath], before the recipient is removed. */
    var onUnlink: () -> Unit = {}

    /** Whether the process still runs; [vanish] and [die] clear it. */
    @Volatile
    var answers: Boolean = true
        private set

    /**
     * Pings fail although the process runs, as a ping transaction that fails for another reason
     * than the death of the process does (a full Binder buffer: FAILED_TRANSACTION).
     */
    @Volatile
    var pingFails: Boolean = false

    /** Set once [die] delivered the death notices, or a ping found the process gone. */
    @Volatile
    private var deathKnown = false

    /** How often [pingBinder] was called. */
    @Volatile
    var pings: Int = 0
        private set

    /** Runs inside [pingBinder], before it answers. */
    var onPing: () -> Unit = {}

    /** Runs inside [asBinder]. */
    @Volatile
    var onAsBinder: () -> Unit = {}

    fun die() {
        answers = false
        deathKnown = true
        recipients.toList().forEach { it.binderDied() }
    }

    /** The process is gone, but its death notice has not been delivered (yet). */
    fun vanish() {
        answers = false
    }

    /**
     * Asks the process, like a ping transaction: false once it is gone, notice or not, and while
     * [pingFails]. One that finds the process gone makes [isBinderAlive] false.
     */
    override fun pingBinder(): Boolean {
        pings++
        onPing()
        if (!answers) deathKnown = true
        return answers && !pingFails
    }

    /**
     * Like a BinderProxy's: the last known death state, from the death notices or from a
     * transaction made after the death.
     */
    override fun isBinderAlive(): Boolean = !deathKnown

    override fun asBinder(): IBinder {
        onAsBinder()
        return super.asBinder()
    }

    override fun linkToDeath(
        recipient: IBinder.DeathRecipient,
        flags: Int,
    ) {
        if (failLink) throw RemoteException("already dead")
        recipients += recipient
    }

    override fun unlinkToDeath(
        recipient: IBinder.DeathRecipient,
        flags: Int,
    ): Boolean {
        onUnlink()
        return recipients.remove(recipient)
    }

    override fun protocolVersion(): Int {
        calls += "protocolVersion"
        failProtocol?.let { throw it }
        return protocol
    }

    override fun identity(): IntArray {
        calls += "identity"
        onIdentity()
        failIdentity?.let { throw it }
        return reportedIdentity
    }

    override fun releaseAll() {
        calls += "releaseAll"
        failRelease?.let { throw it }
    }

    override fun shutdown() {
        calls += "shutdown"
    }

    override fun probe(): Bundle = onProbe()

    override fun createDisplay(
        s: Surface?,
        w: Int,
        h: Int,
        dpi: Int,
    ): Int {
        calls += "createDisplay"
        return onCreateDisplay()
    }

    override fun releaseDisplay(displayId: Int): Unit = throw PrivilegedError.notImplemented("releaseDisplay")

    override fun startActivity(
        displayId: Int,
        intent: Intent?,
        userId: Int,
        cold: Boolean,
    ): Int = throw PrivilegedError.notImplemented("startActivity")

    override fun topTask(displayId: Int): Int = throw PrivilegedError.notImplemented("topTask")

    override fun moveTask(
        taskId: Int,
        displayId: Int,
    ): Boolean = throw PrivilegedError.notImplemented("moveTask")

    override fun watchMainScreen(windowMs: Int): Int = throw PrivilegedError.notImplemented("watchMainScreen")

    override fun mainArrivals(sinceUptimeMs: Long): Bundle = throw PrivilegedError.notImplemented("mainArrivals")

    override fun injectStroke(
        displayId: Int,
        xs: IntArray?,
        ys: IntArray?,
        t: LongArray?,
    ): Boolean = throw PrivilegedError.notImplemented("injectStroke")

    override fun injectKey(
        displayId: Int,
        keyCode: Int,
    ): Boolean = throw PrivilegedError.notImplemented("injectKey")

    override fun setAudioMuted(
        pkg: String?,
        muted: Boolean,
    ): Boolean = throw PrivilegedError.notImplemented("setAudioMuted")

    override fun grantSelf(permission: String?): Int = throw PrivilegedError.notImplemented("grantSelf")

    override fun taskOnTop(displayId: Int): TaskOnTop = throw PrivilegedError.notImplemented("taskOnTop")

    companion object {
        const val PID = 4242
    }
}
