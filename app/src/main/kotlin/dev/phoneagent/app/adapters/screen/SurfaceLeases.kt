package dev.phoneagent.app.adapters.screen

/**
 * The leases on the device's surfaces, one per display: a call of a task's screen port holds its
 * display's lease while it runs ([LeasedScreen]), so no two calls are in one surface at once, also
 * when they come from two ports. That can happen once a stop is given up at its deadline (phase1
 * §3.7): a call of the stopped run may still be under way when the next run of the task, which
 * keeps the port, or a new task (the phone's or a computer's), with a port of its own on the same
 * display, makes its first call. A call is under way until it returns; a read of the display it
 * gave up when it was stopped may still be running then, outside the lease ([LeasedScreen]).
 *
 * One for the process ([PROCESS]), which every task's port uses. Taking a lease never waits.
 * Thread-safe.
 *
 * Not leased: the debug self-checks, which build ports of their own, and what the app reads from
 * the accessibility service outside a task's port.
 */
internal class SurfaceLeases {
    private val held = HashSet<Int>()

    /** Takes the lease of display [displayId]; `false`, changing nothing, while a call holds it. */
    fun take(displayId: Int): Boolean = synchronized(held) { held.add(displayId) }

    /** Gives back the lease of display [displayId], taken with [take]. */
    fun give(displayId: Int) {
        synchronized(held) { held.remove(displayId) }
    }

    companion object {
        /** The process's leases. */
        val PROCESS: SurfaceLeases = SurfaceLeases()
    }
}
